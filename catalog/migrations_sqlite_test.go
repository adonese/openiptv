package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"strings"
	"time"

	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

type schemaMigration struct {
	Version int
	Name    string
	Up      string
	Down    string
	Repair  bool
}

var mainSchemaMigrations = []schemaMigration{
	{
		Version: 1,
		Name:    "catalog_and_playback_baseline",
		Up:      schemaSQL,
		Repair:  true,
	},
	{
		Version: 2,
		Name:    "durable_workflow_queue",
		Up:      workflowQueueSchemaSQL,
		Down: `
DROP INDEX IF EXISTS workflow_jobs_source_claim;
DROP INDEX IF EXISTS workflow_jobs_claim_ready;
DROP INDEX IF EXISTS workflow_jobs_state_run_after;
DROP TABLE IF EXISTS workflow_jobs;
`,
	},
	{
		Version: 3,
		Name:    "profiles_interactions_and_feedback",
		Up:      interactionSchemaSQL,
		Repair:  true,
		Down: `
DROP INDEX IF EXISTS recommendation_feedback_profile_active;
DROP INDEX IF EXISTS interaction_events_profile_subject_time;
DROP INDEX IF EXISTS interaction_events_profile_type_time;
DROP TABLE IF EXISTS recommendation_feedback;
DROP TABLE IF EXISTS recommendation_exposures;
DROP TABLE IF EXISTS interaction_events;
DROP TABLE IF EXISTS profiles;
`,
	},
	{
		Version: 4,
		Name:    "canonical_offerings_and_recommendation_snapshots",
		Up:      recommendationSnapshotSchemaSQL,
		Down: `
DROP TABLE IF EXISTS recommendation_active_snapshots;
DROP TABLE IF EXISTS recommendation_snapshot_items;
DROP TABLE IF EXISTS recommendation_snapshot_rows;
DROP TABLE IF EXISTS recommendation_snapshots;
DROP TABLE IF EXISTS catalog_offerings;
DROP TABLE IF EXISTS content_work_external_identities;
DROP TABLE IF EXISTS content_work_aliases;
DROP TABLE IF EXISTS content_works;
`,
	},
	{
		Version: 5,
		Name:    "provenance_metadata_and_source_budgets",
		Up:      metadataPersistenceSchemaSQL,
		Down:    metadataPersistenceDownSQL,
	},
	{
		Version: 6,
		Name:    "snapshot_items_survive_catalog_rotation",
		Up:      recommendationSnapshotItemsCatalogRotationUpSQL,
		Down:    recommendationSnapshotItemsCatalogRotationDownSQL,
	},
	{
		Version: 7,
		Name:    "incremental_recommendation_pipeline_state",
		Up:      recommendationPipelineStateSchemaSQL,
		Down:    recommendationPipelineStateDownSQL,
	},
	{
		Version: 8,
		Name:    "durable_interaction_effects",
		Up:      interactionEffectsSchemaSQL,
		Down:    interactionEffectsDownSQL,
	},
	{
		Version: 9,
		Name:    "bounded_status_and_identity_queries",
		Up:      statusHealthCountsSchemaSQL,
		Down:    statusHealthCountsDownSQL,
	},
	{
		Version: 10,
		Name:    "bounded_vod_detail_cache",
		Up:      vodDetailCacheSchemaSQL,
		Down:    vodDetailCacheDownSQL,
	},
	{
		Version: 11,
		Name:    "account_scoped_personalization",
		Up:      accountPersonalizationSchemaSQL,
		Down:    accountPersonalizationDownSQL,
	},
	{
		Version: 12,
		Name:    "account_subtitle_preferences",
		Up:      accountSubtitlePreferenceSchemaSQL,
		Down:    accountSubtitlePreferenceDownSQL,
	},
	{
		Version: 13,
		Name:    "private_media_segments",
		Up:      mediaSegmentSchemaSQL,
		Down:    mediaSegmentDownSQL,
	},
	{
		Version: 14,
		Name:    "skipdb_dump_snapshot",
		Up:      skipDBDumpSchemaSQL,
		Down:    skipDBDumpDownSQL,
	},
	{
		Version: 15,
		Name:    "video_track_observations",
		Up:      videoTrackObservationSchemaSQL,
		Down:    videoTrackObservationDownSQL,
	},
	{
		Version: 16,
		Name:    "tmdb_imdb_identity_cache",
		Up:      tmdbIMDbMappingSchemaSQL,
		Down:    tmdbIMDbMappingDownSQL,
	},
	{
		Version: 17,
		Name:    "account_sync_events",
		Up:      accountSyncSchemaSQL,
		Down:    accountSyncDownSQL,
	},
	{
		Version: 18,
		Name:    "category_groups_and_football_fixtures",
		Up:      categoryGroupsFootballFixturesSQLiteSchemaSQL,
		Down:    categoryGroupsFootballFixturesSQLiteDownSQL,
	},
	{
		Version: 19,
		Name:    "recommendation_discovery_pagination",
		Up:      recommendationDiscoveryPaginationSQLiteUpSQL,
		Down:    recommendationDiscoveryPaginationSQLiteDownSQL,
	},
	{
		Version: 20,
		Name:    "account_hidden_channels",
		Up:      accountHiddenChannelSchemaSQL,
		Down:    accountHiddenChannelDownSQL,
	},
	{
		Version: 21,
		Name:    "media_technical_info",
		Up:      mediaTechnicalInfoSchemaSQL,
		Down:    mediaTechnicalInfoDownSQL,
	},
	{
		Version: 22,
		Name:    "stream_probe_jobs",
		Up:      streamProbeSchemaSQL,
		Down:    streamProbeDownSQL,
	},
	{
		Version: 23,
		Name:    "live_vip_category_lookup",
		Up:      liveVIPCategoryLookupSQLiteUpSQL,
		Down:    liveVIPCategoryLookupSQLiteDownSQL,
	},
	{
		Version: 24,
		Name:    "account_catalog_access",
		Up:      catalogAccessTestMigration("up"),
		Down:    catalogAccessTestMigration("down"),
	},
	{
		Version: 25,
		Name:    "profile_offer_health",
		Up:      profileOfferHealthTestMigration("up"),
		Down:    profileOfferHealthTestMigration("down"),
	},
	{
		Version: 26,
		Name:    "managed_catalog_source_state",
		Up:      managedSourceStateTestMigration(),
		Down:    "DROP TABLE IF EXISTS managed_catalog_source_state;",
	},
	{
		Version: 27,
		Name:    "stream_observations",
		Up:      streamObservationSchemaSQL,
		Down:    "DROP TABLE IF EXISTS stream_observations;",
	},
	{
		Version: 28,
		Name:    "exact_content_identity_snapshots",
		Up:      contentIdentitySchemaSQL,
		Down:    contentIdentityDownSQL,
	},
	{
		Version: 29,
		Name:    "football_live_scores",
		Up:      footballLiveScoreTestMigration("up"),
		Down:    footballLiveScoreTestMigration("down"),
	},
	{Version: 30, Name: "recommendation_ratings", Up: recommendationRatingsTestSchema, Down: "DROP TABLE recommendation_ratings;"},
	{Version: 31, Name: "account_search_history", Up: accountSearchHistoryTestSchema, Down: "DROP TABLE account_search_history;"},
	{Version: 32, Name: "episode_metadata", Up: episodeMetadataTestSchema, Down: episodeMetadataTestDownSchema},
	{Version: 33, Name: "progress_reconcile_marks", Up: progressReconcileMarksTestSchema, Down: "DROP TABLE progress_reconcile_marks;"},
	{Version: 34, Name: "identity_epoch_changes", Up: identityEpochChangesTestSchema, Down: "DROP TABLE content_identity_epoch_changes;"},
	{Version: 35, Name: "live_off_air", Up: liveOffAirTestMigration("up"), Down: liveOffAirTestMigration("down")},
	{
		Version: 36, Name: "provider_account_guide",
		Up:   sharedPostgresTestMigration("000031_provider_account_guide", "up"),
		Down: sharedPostgresTestMigration("000031_provider_account_guide", "down"),
	},
	{Version: 37, Name: "media_track_observations", Up: mediaTrackObservationSchemaSQL, Down: mediaTrackObservationDownSQL},
	{
		Version: 38, Name: "content_identity_parser_version",
		Up:   sharedPostgresTestMigration("000033_content_identity_parser_version", "up"),
		Down: sharedPostgresTestMigration("000033_content_identity_parser_version", "down"),
	},
	{
		Version: 39, Name: "account_viewer_profiles",
		Up:   sharedPostgresTestMigration("000034_account_viewer_profiles", "up"),
		Down: sharedPostgresTestMigration("000034_account_viewer_profiles", "down"),
	},
	{
		Version: 40, Name: "sports_guide",
		Up:   sharedPostgresTestMigration("000035_sports_guide", "up"),
		Down: sharedPostgresTestMigration("000035_sports_guide", "down"),
	},
	{
		Version: 41, Name: "subtitle_translations",
		Up:   sharedPostgresTestMigration("000036_subtitle_translations", "up"),
		Down: sharedPostgresTestMigration("000036_subtitle_translations", "down"),
	},
	{
		Version: 42, Name: "subtitle_translation_cues",
		Up:   sharedPostgresTestMigration("000037_subtitle_translation_cues", "up"),
		Down: sharedPostgresTestMigration("000037_subtitle_translation_cues", "down"),
	},
	{
		Version: 43, Name: "playback_sessions",
		Up:   sharedPostgresTestMigration("000038_playback_sessions", "up"),
		Down: sharedPostgresTestMigration("000038_playback_sessions", "down"),
	},
	{
		Version: 44, Name: "remove_legacy_media_search",
		// Only the historical SQLite scorer still reads search_text.
		Up:   "DROP INDEX IF EXISTS media_name;",
		Down: "CREATE INDEX media_name ON media(name COLLATE NOCASE);",
	},
	{
		Version: 45, Name: "stream_probe_claim_order",
		Up:   "CREATE INDEX stream_probe_jobs_claim_order ON stream_probe_jobs(priority DESC, due_at, episode_id);",
		Down: "DROP INDEX stream_probe_jobs_claim_order;",
	},
	{
		Version: 46, Name: "stream_observation_redaction",
		Up:   sharedPostgresTestMigration("000041_stream_observation_redaction", "up"),
		Down: sharedPostgresTestMigration("000041_stream_observation_redaction", "down"),
	},
	{
		Version: 47, Name: "live_channel_kinds",
		Up:   sharedPostgresTestMigration("000042_live_channel_kinds", "up"),
		Down: sharedPostgresTestMigration("000042_live_channel_kinds", "down"),
	},
	{
		Version: 48, Name: "media_genres",
		Up:   sharedPostgresTestMigration("000043_media_genres", "up"),
		Down: sharedPostgresTestMigration("000043_media_genres", "down"),
	},
	{Version: 49, Name: "anime_filler", Up: animeFillerTestSchema, Down: animeFillerTestDownSchema},
	{Version: 50, Name: "tv_remote", Up: sharedPostgresTestMigration("000045_tv_remote", "up"), Down: sharedPostgresTestMigration("000045_tv_remote", "down")},
	{Version: 51, Name: "sports_guide_indexes", Up: sharedPostgresTestMigration("000046_sports_guide_indexes", "up"), Down: sharedPostgresTestMigration("000046_sports_guide_indexes", "down")},
	{Version: 52, Name: "media_genre_counts", Up: sharedPostgresTestMigration("000047_media_genre_counts", "up"), Down: sharedPostgresTestMigration("000047_media_genre_counts", "down")},
	{Version: 53, Name: "viewing_context", Up: sharedPostgresTestMigration("000048_viewing_context", "up"), Down: sharedPostgresTestMigration("000048_viewing_context", "down")},
	{Version: 54, Name: "subtitle_search_files", Up: sharedPostgresTestMigration("000049_subtitle_search_files", "up"), Down: sharedPostgresTestMigration("000049_subtitle_search_files", "down")},
	{Version: 55, Name: "interaction_surface", Up: sharedPostgresTestMigration("000050_interaction_surface", "up"), Down: sharedPostgresTestMigration("000050_interaction_surface", "down")},
	{Version: 56, Name: "episode_stream_tracks", Up: sharedPostgresTestMigration("000051_episode_stream_tracks", "up"), Down: sharedPostgresTestMigration("000051_episode_stream_tracks", "down")},
	{Version: 57, Name: "media_genre_pending", Up: genrePendingSQLiteSchema, Down: genrePendingSQLiteDown},
	{Version: 58, Name: "tmdb_title_search", Up: sharedPostgresTestMigration("000054_tmdb_title_search", "up"), Down: sharedPostgresTestMigration("000054_tmdb_title_search", "down")},
	{Version: 59, Name: "sports_guide_fallback", Up: sharedPostgresTestMigration("000055_sports_guide_fallback", "up"), Down: sharedPostgresTestMigration("000055_sports_guide_fallback", "down")},
	{Version: 60, Name: "vod_audio_preferences", Up: sharedPostgresTestMigration("000056_vod_audio_preferences", "up"), Down: sharedPostgresTestMigration("000056_vod_audio_preferences", "down")},
}

// sharedPostgresTestMigration reads a PostgreSQL migration whose SQL is
// portable to the SQLite harness.
func sharedPostgresTestMigration(name, direction string) string {
	data, err := dbmigrations.Files.ReadFile("postgres/main/" + name + "." + direction + ".sql")
	if err != nil {
		panic(err)
	}
	return string(data)
}

// liveOffAirTestMigration reads PostgreSQL migration 000030, whose SQL is
// shared with the SQLite harness.
func liveOffAirTestMigration(direction string) string {
	data, err := dbmigrations.Files.ReadFile("postgres/main/000030_live_off_air." + direction + ".sql")
	if err != nil {
		panic(err)
	}
	return string(data)
}

// animeFillerTestSchema mirrors PostgreSQL migration 000044. SQLite cannot
// swap a CHECK constraint, so media_segments is rebuilt with 'aniskip'.
var animeFillerTestSchema = `
CREATE TABLE anime_mappings(
    mal_id BIGINT PRIMARY KEY CHECK(mal_id BETWEEN 1 AND 9999999999),
    tmdb_id BIGINT NOT NULL CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    tmdb_season BIGINT CHECK(tmdb_season IS NULL OR tmdb_season BETWEEN 0 AND 9999),
    tmdb_episode_offset BIGINT NOT NULL DEFAULT 0 CHECK(tmdb_episode_offset BETWEEN 0 AND 100000),
    anime_type TEXT NOT NULL CHECK(length(anime_type) <= 16)
);
CREATE INDEX anime_mappings_tmdb ON anime_mappings(tmdb_id);
CREATE TABLE anime_source_fetches(
    source TEXT NOT NULL CHECK(source IN ('fribb', 'animefillerlist', 'myanimelist', 'aniskip')),
    source_key TEXT NOT NULL CHECK(length(source_key) BETWEEN 1 AND 256),
    status TEXT NOT NULL CHECK(status IN ('FOUND', 'NOT_FOUND')),
    detail TEXT NOT NULL DEFAULT '' CHECK(length(detail) <= 16384),
    fetched_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL CHECK(expires_at > fetched_at),
    PRIMARY KEY(source, source_key)
);
CREATE TABLE anime_filler_shows(
    slug TEXT PRIMARY KEY CHECK(length(slug) BETWEEN 1 AND 256),
    name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 512)
);
CREATE TABLE anime_source_episodes(
    source TEXT NOT NULL CHECK(source IN ('animefillerlist', 'myanimelist')),
    source_key TEXT NOT NULL CHECK(length(source_key) BETWEEN 1 AND 256),
    episode_number BIGINT NOT NULL CHECK(episode_number BETWEEN 1 AND 100000),
    kind TEXT NOT NULL CHECK(kind IN ('CANON', 'MIXED', 'FILLER', 'RECAP', 'ANIME_CANON')),
    aired TEXT NOT NULL DEFAULT '' CHECK(aired='' OR length(aired)=10),
    PRIMARY KEY(source, source_key, episode_number)
);
CREATE TABLE anime_episode_labels(
    episode_id TEXT PRIMARY KEY REFERENCES episodes(id) ON DELETE CASCADE,
    series_id TEXT NOT NULL CHECK(length(series_id) BETWEEN 1 AND 512),
    season_number BIGINT NOT NULL,
    episode_number BIGINT NOT NULL,
    mal_id BIGINT NOT NULL CHECK(mal_id BETWEEN 1 AND 9999999999),
    absolute_number BIGINT NOT NULL CHECK(absolute_number BETWEEN 1 AND 100000),
    kind TEXT NOT NULL CHECK(kind IN ('CANON', 'MIXED', 'FILLER', 'RECAP', 'ANIME_CANON')),
    skippable BIGINT NOT NULL CHECK(skippable IN (0, 1)),
    sources TEXT NOT NULL CHECK(sources IN ('animefillerlist', 'myanimelist', 'animefillerlist,myanimelist')),
    algorithm_version TEXT NOT NULL CHECK(length(algorithm_version) BETWEEN 1 AND 128),
    resolved_at BIGINT NOT NULL
);
CREATE INDEX anime_episode_labels_series ON anime_episode_labels(series_id);
CREATE TABLE anime_series_status(
    series_id TEXT PRIMARY KEY CHECK(length(series_id) BETWEEN 1 AND 512),
    tmdb_id BIGINT NOT NULL CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    status TEXT NOT NULL CHECK(status IN ('LABELLED', 'NO_LINKS', 'NO_SOURCES', 'UNVALIDATED')),
    reason TEXT NOT NULL DEFAULT '' CHECK(length(reason) <= 1024),
    labelled_episodes BIGINT NOT NULL DEFAULT 0 CHECK(labelled_episodes >= 0),
    skippable_episodes BIGINT NOT NULL DEFAULT 0 CHECK(skippable_episodes >= 0),
    resolved_at BIGINT NOT NULL
);
` + rebuildMediaSegmentsTestSQL("'skipdb', 'intro_skipper', 'aniskip'", "media_segments_before_aniskip")

var animeFillerTestDownSchema = `
DROP TABLE anime_series_status;
DROP INDEX anime_episode_labels_series;
DROP TABLE anime_episode_labels;
DROP TABLE anime_source_episodes;
DROP TABLE anime_filler_shows;
DROP TABLE anime_source_fetches;
DROP INDEX anime_mappings_tmdb;
DROP TABLE anime_mappings;
DELETE FROM media_segments WHERE source='aniskip';
` + rebuildMediaSegmentsTestSQL("'skipdb', 'intro_skipper'", "media_segments_with_aniskip")

// rebuildMediaSegmentsTestSQL recreates media_segments with another source
// list, keeping its rows.
func rebuildMediaSegmentsTestSQL(sources, temporary string) string {
	schema := strings.Replace(mediaSegmentSchemaSQL, "'skipdb', 'intro_skipper'", sources, 1)
	if !strings.Contains(schema, "source IN ("+sources+")") {
		panic("media segment test schema has no source list")
	}
	return `
ALTER TABLE media_segments RENAME TO ` + temporary + `;
DROP INDEX media_segments_media_priority;
DROP INDEX media_segments_identity;
` + schema + `
INSERT INTO media_segments SELECT * FROM ` + temporary + `;
DROP TABLE ` + temporary + `;
`
}

// identityEpochChangesTestSchema mirrors PostgreSQL migration 000028.
const identityEpochChangesTestSchema = `
CREATE TABLE content_identity_epoch_changes(
    revision BIGINT NOT NULL CHECK(revision >= 1),
    media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'SERIES')),
    title_key TEXT NOT NULL,
    imdb_id TEXT NOT NULL,
    tmdb_id TEXT NOT NULL,
    tvdb_id TEXT NOT NULL,
    created_at BIGINT NOT NULL
);
CREATE INDEX content_identity_epoch_changes_revision ON content_identity_epoch_changes(revision);
CREATE INDEX content_identity_epoch_changes_created_at ON content_identity_epoch_changes(created_at);
`

// progressReconcileMarksTestSchema mirrors PostgreSQL migration 000027.
const progressReconcileMarksTestSchema = `
CREATE TABLE progress_reconcile_marks(
    scope_key TEXT PRIMARY KEY CHECK(length(scope_key) BETWEEN 1 AND 128),
    revision BIGINT NOT NULL CHECK(revision >= 1),
    reconciled_at BIGINT NOT NULL
);
`

// episodeMetadataTestSchema mirrors PostgreSQL migration 000026 for the
// SQLite behavior fixtures (no regular-expression or jsonb checks).
const episodeMetadataTestSchema = `
CREATE TABLE tmdb_tv_series(
    tmdb_id BIGINT PRIMARY KEY CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    status TEXT NOT NULL CHECK(status IN ('FOUND', 'NOT_FOUND')),
    seasons_json TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(seasons_json) AND length(seasons_json) <= 65536),
    source_version TEXT NOT NULL CHECK(length(source_version) BETWEEN 1 AND 128),
    fetched_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL CHECK(expires_at > fetched_at)
);
CREATE TABLE tmdb_tv_seasons(
    tmdb_id BIGINT NOT NULL CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    season_number BIGINT NOT NULL CHECK(season_number BETWEEN 0 AND 9999),
    language TEXT NOT NULL CHECK(length(language)=5),
    status TEXT NOT NULL CHECK(status IN ('FOUND', 'NOT_FOUND')),
    episode_count BIGINT NOT NULL DEFAULT 0 CHECK(episode_count BETWEEN 0 AND 10000),
    air_date TEXT NOT NULL DEFAULT '' CHECK(air_date='' OR length(air_date)=10),
    source_version TEXT NOT NULL CHECK(length(source_version) BETWEEN 1 AND 128),
    fetched_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL CHECK(expires_at > fetched_at),
    PRIMARY KEY(tmdb_id, season_number, language)
);
CREATE TABLE tmdb_tv_episodes(
    tmdb_id BIGINT NOT NULL,
    season_number BIGINT NOT NULL,
    language TEXT NOT NULL,
    episode_number BIGINT NOT NULL CHECK(episode_number BETWEEN 0 AND 100000),
    tmdb_episode_id BIGINT NOT NULL DEFAULT 0 CHECK(tmdb_episode_id >= 0),
    name TEXT NOT NULL DEFAULT '' CHECK(length(name) <= 512),
    overview TEXT NOT NULL DEFAULT '' CHECK(length(overview) <= 4000),
    still_path TEXT NOT NULL DEFAULT '' CHECK(still_path='' OR substr(still_path, 1, 1)='/'),
    air_date TEXT NOT NULL DEFAULT '' CHECK(air_date='' OR length(air_date)=10),
    runtime_minutes BIGINT CHECK(runtime_minutes IS NULL OR runtime_minutes BETWEEN 1 AND 1440),
    fetched_at BIGINT NOT NULL,
    PRIMARY KEY(tmdb_id, season_number, language, episode_number),
    FOREIGN KEY(tmdb_id, season_number, language)
        REFERENCES tmdb_tv_seasons(tmdb_id, season_number, language) ON DELETE CASCADE
);
CREATE TABLE episode_tmdb_links(
    episode_id TEXT PRIMARY KEY REFERENCES episodes(id) ON DELETE CASCADE,
    series_id TEXT NOT NULL CHECK(length(series_id) BETWEEN 1 AND 512),
    season_number BIGINT NOT NULL,
    episode_number BIGINT NOT NULL,
    tmdb_id BIGINT NOT NULL CHECK(tmdb_id BETWEEN 1 AND 9999999999),
    tmdb_season BIGINT NOT NULL CHECK(tmdb_season BETWEEN 0 AND 9999),
    tmdb_episode BIGINT NOT NULL CHECK(tmdb_episode BETWEEN 0 AND 100000),
    match_method TEXT NOT NULL CHECK(match_method IN ('DIRECT', 'ABSOLUTE', 'YEAR_SEASON', 'SPECIAL')),
    confidence DOUBLE PRECISION NOT NULL CHECK(confidence > 0 AND confidence <= 1),
    preferred_language TEXT NOT NULL CHECK(length(preferred_language)=5),
    episode_set_sha256 TEXT NOT NULL CHECK(length(episode_set_sha256)=64),
    algorithm_version TEXT NOT NULL CHECK(length(algorithm_version) BETWEEN 1 AND 128),
    matched_at BIGINT NOT NULL
);
CREATE INDEX episode_tmdb_links_series_season ON episode_tmdb_links(series_id, season_number);
CREATE INDEX episode_tmdb_links_tmdb ON episode_tmdb_links(tmdb_id, tmdb_season, tmdb_episode);
CREATE TABLE episode_metadata_backfill(
    singleton BIGINT PRIMARY KEY CHECK(singleton=1),
    running BIGINT NOT NULL DEFAULT 0 CHECK(running IN (0, 1)),
    phase TEXT NOT NULL DEFAULT 'WATCHED' CHECK(phase IN ('WATCHED', 'RECENT', 'REST', 'DONE')),
    cursor_ts BIGINT NOT NULL DEFAULT 0,
    cursor_id TEXT NOT NULL DEFAULT '' CHECK(length(cursor_id) <= 512),
    recent_since BIGINT NOT NULL DEFAULT 0,
    series_scanned BIGINT NOT NULL DEFAULT 0 CHECK(series_scanned >= 0),
    seasons_enqueued BIGINT NOT NULL DEFAULT 0 CHECK(seasons_enqueued >= 0),
    started_at BIGINT,
    completed_at BIGINT,
    updated_at BIGINT NOT NULL
);
`

const episodeMetadataTestDownSchema = `
DROP TABLE episode_metadata_backfill;
DROP INDEX episode_tmdb_links_tmdb;
DROP INDEX episode_tmdb_links_series_season;
DROP TABLE episode_tmdb_links;
DROP TABLE tmdb_tv_episodes;
DROP TABLE tmdb_tv_seasons;
DROP TABLE tmdb_tv_series;
`

const recommendationRatingsTestSchema = `
CREATE TABLE recommendation_ratings(
    profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
    subject_type TEXT NOT NULL CHECK(subject_type IN ('WORK', 'MEDIA', 'OFFER')),
    subject_id TEXT NOT NULL CHECK(length(subject_id) BETWEEN 1 AND 256),
    rating TEXT NOT NULL CHECK(rating IN ('loved_it', 'liked_it', 'not_my_thing', 'clear_rating')),
    canonical_work_id TEXT NOT NULL DEFAULT '',
    offer_id TEXT NOT NULL DEFAULT '',
    media_id TEXT NOT NULL DEFAULT '',
    event_at BIGINT NOT NULL,
    source_event_id TEXT NOT NULL,
    updated_at BIGINT NOT NULL,
    PRIMARY KEY(profile_id, subject_type, subject_id),
    FOREIGN KEY(profile_id, source_event_id) REFERENCES interaction_events(profile_id, event_id)
);
CREATE INDEX recommendation_ratings_profile_time
    ON recommendation_ratings(profile_id, event_at DESC, source_event_id DESC);
`

func footballLiveScoreTestMigration(direction string) string {
	data, err := dbmigrations.Files.ReadFile("postgres/main/000023_football_live_scores." + direction + ".sql")
	if err != nil {
		panic(err)
	}
	return string(data)
}

func managedSourceStateTestMigration() string {
	data, err := dbmigrations.Files.ReadFile("postgres/main/000018_managed_catalog_source_state.up.sql")
	if err != nil {
		panic(err)
	}
	return string(data)
}

func catalogAccessTestMigration(direction string) string {
	if direction == "down" {
		return "DROP TABLE IF EXISTS account_catalog_access;"
	}
	data, err := dbmigrations.Files.ReadFile("postgres/main/000016_account_catalog_access." + direction + ".sql")
	if err != nil {
		panic(err)
	}
	return string(data)
}

func profileOfferHealthTestMigration(direction string) string {
	data, err := dbmigrations.Files.ReadFile("postgres/main/000017_profile_offer_health." + direction + ".sql")
	if err != nil {
		panic(err)
	}
	return string(data)
}

var archiveSchemaMigrations = []schemaMigration{
	{
		Version: 1,
		Name:    "catalog_archive_baseline",
		Up:      archiveSchemaSQL,
		Repair:  true,
	},
}

const schemaMigrationsTableSQL = `
CREATE TABLE IF NOT EXISTS schema_migrations(
	version INTEGER PRIMARY KEY,
	name TEXT NOT NULL UNIQUE,
	checksum TEXT NOT NULL,
	applied_at INTEGER NOT NULL
);
`

func applySchemaMigrations(ctx context.Context, db *sql.DB, migrations []schemaMigration) error {
	if err := validateSchemaMigrations(migrations); err != nil {
		return err
	}
	if err := withSQLTransaction(ctx, db, func(tx *sql.Tx) error {
		_, err := tx.ExecContext(ctx, schemaMigrationsTableSQL)
		return err
	}); err != nil {
		return fmt.Errorf("create schema migration ledger: %w", err)
	}
	if err := validateAppliedSchemaMigrations(ctx, db, migrations); err != nil {
		return err
	}

	for _, migration := range migrations {
		var storedName, storedChecksum string
		err := db.QueryRowContext(ctx, `
			SELECT name, checksum
			FROM schema_migrations
			WHERE version=?
		`, migration.Version).Scan(&storedName, &storedChecksum)
		switch {
		case err == nil:
			if storedName != migration.Name || storedChecksum != migrationChecksum(migration) {
				return fmt.Errorf("schema migration %d checksum or name does not match the applied ledger", migration.Version)
			}
			if migration.Repair {
				if err := withSQLTransaction(ctx, db, func(tx *sql.Tx) error {
					_, err := tx.ExecContext(ctx, migration.Up)
					return err
				}); err != nil {
					return fmt.Errorf("repair schema migration %d (%s): %w", migration.Version, migration.Name, err)
				}
			}
			continue
		case !errors.Is(err, sql.ErrNoRows):
			return fmt.Errorf("read schema migration %d: %w", migration.Version, err)
		}

		if err := withSQLTransaction(ctx, db, func(tx *sql.Tx) error {
			if _, err := tx.ExecContext(ctx, migration.Up); err != nil {
				return err
			}
			_, err := tx.ExecContext(ctx, `
				INSERT INTO schema_migrations(version, name, checksum, applied_at)
				VALUES(?, ?, ?, ?)
			`, migration.Version, migration.Name, migrationChecksum(migration), time.Now().UTC().UnixMilli())
			return err
		}); err != nil {
			return fmt.Errorf("apply schema migration %d (%s): %w", migration.Version, migration.Name, err)
		}
	}
	return nil
}

func validateAppliedSchemaMigrations(ctx context.Context, db *sql.DB, migrations []schemaMigration) error {
	rows, err := db.QueryContext(ctx, `SELECT version, name, checksum FROM schema_migrations ORDER BY version`)
	if err != nil {
		return fmt.Errorf("read schema migration ledger: %w", err)
	}
	defer rows.Close()

	expectedVersion := 1
	for rows.Next() {
		var version int
		var name, checksum string
		if err := rows.Scan(&version, &name, &checksum); err != nil {
			return fmt.Errorf("scan schema migration ledger: %w", err)
		}
		if version < 1 || version > len(migrations) {
			return fmt.Errorf("database has unknown schema migration version %d", version)
		}
		if version != expectedVersion {
			return fmt.Errorf("schema migration ledger is missing version %d", expectedVersion)
		}
		migration := migrations[version-1]
		if migration.Version != version || migration.Name != name || migrationChecksum(migration) != checksum {
			return fmt.Errorf("schema migration %d checksum or name does not match the applied ledger", version)
		}
		expectedVersion++
	}
	if err := rows.Err(); err != nil {
		return fmt.Errorf("read schema migration ledger: %w", err)
	}
	return nil
}

func rollbackSchemaMigration(ctx context.Context, db *sql.DB, migration schemaMigration) error {
	if migration.Down == "" {
		return fmt.Errorf("schema migration %d (%s) is irreversible", migration.Version, migration.Name)
	}
	return withSQLTransaction(ctx, db, func(tx *sql.Tx) error {
		var latestVersion int
		if err := tx.QueryRowContext(ctx, `SELECT COALESCE(MAX(version), 0) FROM schema_migrations`).Scan(&latestVersion); err != nil {
			return err
		}
		if latestVersion != migration.Version {
			return fmt.Errorf("schema migration %d is not the latest applied migration", migration.Version)
		}
		var storedName, storedChecksum string
		if err := tx.QueryRowContext(ctx, `
			SELECT name, checksum FROM schema_migrations WHERE version=?
		`, migration.Version).Scan(&storedName, &storedChecksum); err != nil {
			return err
		}
		if storedName != migration.Name || storedChecksum != migrationChecksum(migration) {
			return fmt.Errorf("schema migration %d checksum or name does not match the applied ledger", migration.Version)
		}
		if _, err := tx.ExecContext(ctx, migration.Down); err != nil {
			return err
		}
		result, err := tx.ExecContext(ctx, `DELETE FROM schema_migrations WHERE version=?`, migration.Version)
		if err != nil {
			return err
		}
		changed, err := result.RowsAffected()
		if err != nil {
			return err
		}
		if changed != 1 {
			return fmt.Errorf("schema migration %d ledger row disappeared during rollback", migration.Version)
		}
		return nil
	})
}

func rollbackMainSchemaAfter(ctx context.Context, db *sql.DB, retainedVersion int) error {
	for index := len(mainSchemaMigrations) - 1; index >= 0; index-- {
		migration := mainSchemaMigrations[index]
		if migration.Version <= retainedVersion {
			break
		}
		if err := rollbackSchemaMigration(ctx, db, migration); err != nil {
			return fmt.Errorf("rollback v%d: %w", migration.Version, err)
		}
	}
	return nil
}

func validateSchemaMigrations(migrations []schemaMigration) error {
	for index, migration := range migrations {
		expected := index + 1
		if migration.Version != expected {
			return fmt.Errorf("schema migration version %d is out of sequence; expected %d", migration.Version, expected)
		}
		if migration.Name == "" || migration.Up == "" {
			return fmt.Errorf("schema migration %d must have a name and up statement", migration.Version)
		}
	}
	return nil
}

func migrationChecksum(migration schemaMigration) string {
	sum := sha256.Sum256([]byte(fmt.Sprintf("%d\x00%s\x00%s", migration.Version, migration.Name, migration.Up)))
	return hex.EncodeToString(sum[:])
}

const accountSearchHistoryTestSchema = `
CREATE TABLE account_search_history (
    subject_id TEXT NOT NULL,
    profile_id TEXT NOT NULL,
    query_key TEXT NOT NULL CHECK(length(query_key) BETWEEN 1 AND 200),
    media_type TEXT NOT NULL CHECK(media_type IN ('', 'MOVIE', 'SERIES', 'LIVE')),
    query TEXT NOT NULL CHECK(length(query) BETWEEN 1 AND 200),
    searched_at BIGINT NOT NULL,
    PRIMARY KEY(subject_id, profile_id, query_key, media_type),
    FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE INDEX account_search_history_recent ON account_search_history(subject_id, profile_id, searched_at DESC);
`

const genrePendingSQLiteSchema = `
CREATE TABLE media_genre_pending(kind TEXT NOT NULL,item_id TEXT NOT NULL,stamp TEXT NOT NULL,PRIMARY KEY(kind,item_id));
CREATE TABLE media_genre_checkpoint(provider_id BIGINT PRIMARY KEY,generation BIGINT NOT NULL);
CREATE TRIGGER genre_offering_insert AFTER INSERT ON catalog_offerings BEGIN
    INSERT INTO media_genre_pending VALUES('media',NEW.media_id, hex(randomblob(16))) ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
END;
CREATE TRIGGER genre_offering_delete AFTER DELETE ON catalog_offerings BEGIN
    INSERT INTO media_genre_pending VALUES('media',OLD.media_id, hex(randomblob(16))) ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
END;
CREATE TRIGGER genre_offering_update AFTER UPDATE OF media_id, work_id ON catalog_offerings WHEN OLD.media_id<>NEW.media_id OR OLD.work_id<>NEW.work_id BEGIN
    INSERT INTO media_genre_pending VALUES('media',OLD.media_id, hex(randomblob(16))) ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
    INSERT INTO media_genre_pending VALUES('media',NEW.media_id, hex(randomblob(16))) ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
END;
CREATE TRIGGER genre_details_insert AFTER INSERT ON vod_detail_cache BEGIN
    INSERT INTO media_genre_pending VALUES('media',NEW.media_id, hex(randomblob(16))) ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
END;
CREATE TRIGGER genre_details_delete AFTER DELETE ON vod_detail_cache BEGIN
    INSERT INTO media_genre_pending VALUES('media',OLD.media_id, hex(randomblob(16))) ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
END;
CREATE TRIGGER genre_details_update AFTER UPDATE OF media_id, source_hash, details_hash ON vod_detail_cache WHEN OLD.media_id<>NEW.media_id OR OLD.source_hash<>NEW.source_hash OR OLD.details_hash<>NEW.details_hash BEGIN
    INSERT INTO media_genre_pending VALUES('media',OLD.media_id, hex(randomblob(16))) ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
    INSERT INTO media_genre_pending VALUES('media',NEW.media_id, hex(randomblob(16))) ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
END;
CREATE TRIGGER genre_fact_insert AFTER INSERT ON metadata_facts BEGIN
    INSERT INTO media_genre_pending SELECT 'work', NEW.work_id, hex(randomblob(16)) WHERE NEW.source IN ('tmdb','ai') AND NEW.field IN ('genres','language','country') ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
END;
CREATE TRIGGER genre_fact_update AFTER UPDATE ON metadata_facts BEGIN
    INSERT INTO media_genre_pending SELECT 'work', OLD.work_id, hex(randomblob(16)) WHERE OLD.source IN ('tmdb','ai') AND OLD.field IN ('genres','language','country') ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
    INSERT INTO media_genre_pending SELECT 'work', NEW.work_id, hex(randomblob(16)) WHERE NEW.source IN ('tmdb','ai') AND NEW.field IN ('genres','language','country') ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
END;
CREATE TRIGGER genre_fact_delete AFTER DELETE ON metadata_facts BEGIN
    INSERT INTO media_genre_pending SELECT 'work', OLD.work_id, hex(randomblob(16)) WHERE OLD.source IN ('tmdb','ai') AND OLD.field IN ('genres','language','country') ON CONFLICT(kind,item_id) DO UPDATE SET stamp=excluded.stamp;
END;
`

const genrePendingSQLiteDown = `
DROP TRIGGER genre_offering_insert;
DROP TRIGGER genre_offering_delete;
DROP TRIGGER genre_offering_update;
DROP TRIGGER genre_details_insert;
DROP TRIGGER genre_details_delete;
DROP TRIGGER genre_details_update;
DROP TRIGGER genre_fact_insert;
DROP TRIGGER genre_fact_update;
DROP TRIGGER genre_fact_delete;
DROP TABLE media_genre_checkpoint;
DROP TABLE media_genre_pending;
`
