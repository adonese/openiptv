// Package sqlitemigrate contains the one-time, offline-from-the-serving-binary
// bridge from immutable SQLite snapshots to PostgreSQL. Nothing in this
// package is imported by the OpenIPTV server executable.
package sqlitemigrate

import (
	"time"

	"openiptv/server/iptv-catalog/migrations"
)

type DatabaseSpec struct {
	Name              string
	SQLiteSnapshot    string
	PostgresURL       string
	ExpectedDatabase  string
	MigrationSet      string
	Tables            []string
	TriggerTables     []string
	AfterReconcileSQL []string
	SnapshotValidated bool
}

type DatabaseReport struct {
	Name                   string        `json:"name"`
	SQLiteSnapshot         string        `json:"sqlite_snapshot"`
	SQLiteBytes            int64         `json:"sqlite_bytes"`
	SQLiteSHA256           string        `json:"sqlite_sha256"`
	SQLiteMigrationVersion int           `json:"sqlite_migration_version"`
	PostgresDatabase       string        `json:"postgres_database"`
	StartedAt              time.Time     `json:"started_at"`
	CompletedAt            time.Time     `json:"completed_at"`
	Tables                 []TableReport `json:"tables"`
}

type TableReport struct {
	Name                  string        `json:"name"`
	SourceRows            int64         `json:"source_rows"`
	TargetRows            int64         `json:"target_rows"`
	InsertedOrUpdatedRows int64         `json:"inserted_or_updated_rows"`
	DeletedRows           int64         `json:"deleted_rows"`
	SourceSHA256          string        `json:"source_sha256"`
	TargetSHA256          string        `json:"target_sha256"`
	Duration              time.Duration `json:"duration"`
}

type RunReport struct {
	StartedAt   time.Time      `json:"started_at"`
	CompletedAt time.Time      `json:"completed_at"`
	SnapshotDir string         `json:"snapshot_dir"`
	Main        DatabaseReport `json:"main"`
	Archive     DatabaseReport `json:"archive"`
}

var MainTables = []string{
	"providers",
	"categories",
	"media",
	"stream_checks",
	"episodes",
	"episode_cache",
	"playback_progress",
	"playback_events",
	"catalog_staging_runs",
	"staged_categories",
	"staged_media",
	"sync_runs",
	"archive_media_outbox",
	"archive_category_outbox",
	"workflow_jobs",
	"profiles",
	"interaction_events",
	"recommendation_exposures",
	"recommendation_feedback",
	"content_works",
	"content_work_aliases",
	"content_work_external_identities",
	"catalog_offerings",
	"recommendation_snapshots",
	"recommendation_snapshot_rows",
	"recommendation_snapshot_items",
	"recommendation_active_snapshots",
	"metadata_facts",
	"metadata_overrides",
	"metadata_source_request_windows",
	"metadata_source_stats",
	"recommendation_catalog_index_state",
	"recommendation_pipeline_generations",
	"recommendation_profile_pipeline_state",
	"recommendation_profile_dirty_events",
	"interaction_effects",
	"interaction_offer_health_baselines",
	"vod_detail_cache",
}

var ArchiveTables = []string{
	"archived_media",
	"archived_categories",
	"archive_deliveries",
}

func MainSpec(snapshot, postgresURL, expectedDatabase string) DatabaseSpec {
	return DatabaseSpec{
		Name: "main", SQLiteSnapshot: snapshot, PostgresURL: postgresURL,
		ExpectedDatabase: expectedDatabase, MigrationSet: migrations.Main,
		Tables: MainTables,
		TriggerTables: []string{
			"media", "stream_checks", "recommendation_pipeline_generations",
		},
		AfterReconcileSQL: []string{
			`SELECT openiptv_refresh_catalog_status_counts(NULL)`,
		},
	}
}

func ArchiveSpec(snapshot, postgresURL, expectedDatabase string) DatabaseSpec {
	return DatabaseSpec{
		Name: "archive", SQLiteSnapshot: snapshot, PostgresURL: postgresURL,
		ExpectedDatabase: expectedDatabase, MigrationSet: migrations.Archive,
		Tables: ArchiveTables,
	}
}
