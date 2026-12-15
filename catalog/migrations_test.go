package main

import (
	"database/sql"
	"path/filepath"
	"strings"
	"testing"

	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

func TestLegacyMediaSearchMigrationKeepsBrowseIndexes(t *testing.T) {
	up := sharedPostgresTestMigration("000039_remove_legacy_media_search", "up")
	down := sharedPostgresTestMigration("000039_remove_legacy_media_search", "down")
	for _, fragment := range []string{"DROP INDEX IF EXISTS media_search_text_trgm;", "DROP INDEX IF EXISTS media_name;", "ALTER TABLE media DROP COLUMN search_text;"} {
		if !strings.Contains(up, fragment) {
			t.Errorf("migration missing %q", fragment)
		}
	}
	for _, name := range []string{"media_provider_type_generation_rating", "media_provider_generation_name", "media_paradedb_search"} {
		if strings.Contains(up, name) {
			t.Errorf("migration should retain %s", name)
		}
	}
	for _, fragment := range []string{"ADD COLUMN search_text", "CREATE INDEX media_name", "CREATE INDEX media_search_text_trgm"} {
		if !strings.Contains(down, fragment) {
			t.Errorf("rollback missing %q", fragment)
		}
	}
	store := newMediaSortFixture(t)
	var indexes int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='media_name'`).Scan(&indexes); err != nil || indexes != 0 {
		t.Fatalf("SQLite mirror retained legacy name index: count=%d err=%v", indexes, err)
	}
}

func TestOpenStoreCreatesAndReopensMigrationLedgers(t *testing.T) {
	dir := t.TempDir()
	mainPath := filepath.Join(dir, "catalog.db")
	archivePath := filepath.Join(dir, "catalog.archive.db")

	store, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	mainApplied := migrationLedgerRows(t, store.db)
	archiveApplied := migrationLedgerRows(t, store.archive)
	if len(mainApplied) != len(mainSchemaMigrations) || len(archiveApplied) != len(archiveSchemaMigrations) {
		t.Fatalf("ledger counts main=%d archive=%d", len(mainApplied), len(archiveApplied))
	}
	for index, migration := range mainSchemaMigrations {
		row := mainApplied[index]
		if row.version != migration.Version || row.name != migration.Name || row.checksum != migrationChecksum(migration) {
			t.Fatalf("main migration row %d = %#v", index, row)
		}
	}
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	if got := migrationLedgerRows(t, reopened.db); !equalMigrationLedgerRows(got, mainApplied) {
		t.Fatalf("main ledger changed on reopen: got=%#v want=%#v", got, mainApplied)
	}
	if got := migrationLedgerRows(t, reopened.archive); !equalMigrationLedgerRows(got, archiveApplied) {
		t.Fatalf("archive ledger changed on reopen: got=%#v want=%#v", got, archiveApplied)
	}
}

func TestPostgresSubtitlePreferenceMigrationIsAdditiveAndLossGuarded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000004_account_subtitle_preferences.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000004_account_subtitle_preferences.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"CREATE TABLE account_subtitle_preferences",
		"CREATE TABLE account_subtitle_preference_events",
		"REFERENCES account_profiles(subject_id, profile_id)",
		"CHECK(selection_kind IN ('OFF', 'EMBEDDED', 'OPEN_SUBTITLES'))",
		"CHECK(delay_ms BETWEEN -600000 AND 600000)",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL subtitle migration is missing %q", required)
		}
	}
	if strings.Contains(string(up), "REFERENCES media") {
		t.Fatal("subtitle preferences must survive catalog replacement")
	}
	if !strings.Contains(string(down), "refusing to drop non-empty account subtitle preference tables") {
		t.Fatal("PostgreSQL subtitle rollback is missing its data-loss guard")
	}
}

func TestPostgresPrivateMediaSegmentMigrationIsBoundedAndLossGuarded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000005_private_media_segments.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000005_private_media_segments.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"CREATE TABLE media_segments",
		"PRIMARY KEY(media_id, segment_type, source)",
		"source IN ('skipdb', 'intro_skipper')",
		"end_ms > start_ms",
		"confidence BETWEEN 0 AND 1",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL media segment migration is missing %q", required)
		}
	}
	if strings.Contains(string(up), "stream_url") || strings.Contains(string(up), "headers_json") {
		t.Fatal("media segment storage must not duplicate streams or credentials")
	}
	if !strings.Contains(string(down), "refusing to drop non-empty private media segment table") {
		t.Fatal("PostgreSQL media segment rollback is missing its data-loss guard")
	}
}

func TestPostgresSkipDBSnapshotMigrationIsPrivateBoundedAndLossGuarded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000006_skipdb_dump_snapshot.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000006_skipdb_dump_snapshot.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"CREATE TABLE skipdb_snapshot",
		"CREATE TABLE skipdb_segments",
		"status IN ('approved', 'pending')",
		"skipdb_segments_episode_lookup",
		"source_sha256",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL SkipDB migration is missing %q", required)
		}
	}
	if strings.Contains(string(up), "stream_url") || strings.Contains(string(up), "headers_json") {
		t.Fatal("SkipDB snapshot storage must not contain streams or credentials")
	}
	if !strings.Contains(string(down), "refusing to drop non-empty SkipDB snapshot") {
		t.Fatal("PostgreSQL SkipDB rollback is missing its data-loss guard")
	}
}

func TestPostgresAccountSyncMigrationIsAccountScopedAndLossGuarded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000009_account_sync_events.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000009_account_sync_events.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"CREATE TABLE account_sync_events",
		"PRIMARY KEY(subject_id, profile_id, event_id)",
		"REFERENCES account_profiles(subject_id, profile_id)",
		"status IN ('PENDING', 'ACCEPTED')",
		"payload_hash",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL account sync migration is missing %q", required)
		}
	}
	if !strings.Contains(string(down), "refusing to drop non-empty account sync event ledger") {
		t.Fatal("PostgreSQL account sync rollback is missing its data-loss guard")
	}
}

func TestPostgresHiddenChannelMigrationIsAccountScopedAndLossGuarded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000012_account_hidden_channels.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000012_account_hidden_channels.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"CREATE TABLE account_hidden_channels",
		"CREATE TABLE account_hidden_channel_events",
		"PRIMARY KEY(subject_id, profile_id, media_id)",
		"PRIMARY KEY(subject_id, profile_id, event_id)",
		"REFERENCES account_profiles(subject_id, profile_id)",
		"operation IN ('UPSERT', 'REMOVE')",
		"'hidden_channel'",
		"client_changed_at",
		"CREATE INDEX account_hidden_channels_list",
		"changed_at DESC, event_id DESC, media_id",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL hidden-channel migration is missing %q", required)
		}
	}
	if strings.Contains(string(up), "REFERENCES media") {
		t.Fatal("hidden-channel tombstones must survive catalog replacement")
	}
	if !strings.Contains(string(down), "refusing to drop non-empty account hidden channel state or sync events") {
		t.Fatal("PostgreSQL hidden-channel rollback is missing its data-loss guard")
	}
}

func TestPostgresCategoryGroupFootballFixtureMigrationIsAdditiveAndLossGuarded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000010_category_groups_football_fixtures.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000010_category_groups_football_fixtures.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"ALTER TABLE categories ADD COLUMN IF NOT EXISTS group_id",
		"CREATE TABLE football_fixtures",
		"UNIQUE(source, source_event_id)",
		"football_fixtures_kickoff_id",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL fixture migration is missing %q", required)
		}
	}
	if !strings.Contains(string(down), "refusing to drop non-empty football fixtures table") {
		t.Fatal("PostgreSQL fixture rollback is missing its data-loss guard")
	}
}

func TestPostgresMediaTechnicalInfoMigrationIsAdditiveIndexedAndLossGuarded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000013_media_technical_info.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000013_media_technical_info.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"ALTER TABLE episodes",
		"ADD COLUMN technical_info_json",
		"ALTER TABLE episode_cache",
		"ADD COLUMN source_hash",
		"CREATE TABLE technical_info_refresh_queue",
		"technical_info_refresh_queue_due",
		"ON technical_info_refresh_queue(due_at, media_id)",
		"m.type IN ('MOVIE', 'SERIES')",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL media technical-info migration is missing %q", required)
		}
	}
	if !strings.Contains(string(down), "refusing to discard cached episode technical information") {
		t.Fatal("PostgreSQL media technical-info rollback is missing its data-loss guard")
	}
}

func TestSQLiteMediaTechnicalInfoMigrationPreservesEpisodesAndBackfillsQueue(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "technical-info-migration.db"))
	defer db.Close()
	if err := applySchemaMigrations(t.Context(), db, mainSchemaMigrations[:20]); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(`
		INSERT INTO providers(
			id, name, type, base_url, user_agent, generation, created_at, updated_at
		) VALUES(1, 'migration', 'XTREAM', '', '', 1, 1, 1);
		INSERT INTO media(
			id, provider_id, remote_id, type, name, generation, source_hash,
			created_at, updated_at, last_seen_at
		) VALUES
			('migration:movie', 1, 'movie', 'MOVIE', 'Movie', 1, 'movie-source', 1, 1, 1),
			('migration:series', 1, 'series', 'SERIES', 'Series', 1, 'series-source', 1, 1, 1);
		INSERT INTO episodes(
			id, provider_id, series_id, series_remote_id, season_number,
			episode_number, name, stream_url, fetched_at
		) VALUES('migration:episode', 1, 'migration:series', 'series', 1, 1, 'One', 'https://example.invalid/one', 2);
		INSERT INTO episode_cache(series_id, fetched_at, episode_count)
		VALUES('migration:series', 2, 1);
	`); err != nil {
		t.Fatal(err)
	}
	if err := applySchemaMigrations(t.Context(), db, mainSchemaMigrations); err != nil {
		t.Fatal(err)
	}
	var episodeRows, queueRows int
	if err := db.QueryRow(`SELECT COUNT(*) FROM episodes WHERE id='migration:episode' AND technical_info_json='{}'`).Scan(&episodeRows); err != nil || episodeRows != 1 {
		t.Fatalf("preserved episode rows=%d err=%v", episodeRows, err)
	}
	if err := db.QueryRow(`SELECT COUNT(*) FROM technical_info_refresh_queue`).Scan(&queueRows); err != nil || queueRows != 2 {
		t.Fatalf("backfilled queue rows=%d err=%v", queueRows, err)
	}
	var sourceHash, summaryJSON string
	if err := db.QueryRow(`
		SELECT source_hash, technical_info_json FROM episode_cache WHERE series_id='migration:series'
	`).Scan(&sourceHash, &summaryJSON); err != nil || sourceHash != "series-source" || summaryJSON != "{}" {
		t.Fatalf("backfilled episode cache source=%q technical=%q err=%v", sourceHash, summaryJSON, err)
	}
	if !indexExists(t, db, "technical_info_refresh_queue_due") {
		t.Fatal("technical-info migration omitted its due index")
	}
}

func TestPostgresRecommendationDiscoveryPaginationMigrationIsAdditiveAndLossGuarded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000011_recommendation_discovery_pagination.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000011_recommendation_discovery_pagination.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"'rating', 'popularity', 'backdrop_url'",
		"CHECK(rank BETWEEN 0 AND 99)",
		"ADD COLUMN media_type",
		"ADD COLUMN genres_json",
		"ADD COLUMN original_language",
		"ADD COLUMN origin_country",
		"ADD COLUMN popularity",
		"ADD COLUMN attributions_json",
		"jsonb_typeof(genres_json::jsonb)='array'",
		"jsonb_typeof(attributions_json::jsonb)='array'",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL recommendation discovery migration is missing %q", required)
		}
	}
	if !strings.Contains(string(down), "refusing to discard recommendation discovery or pagination data") {
		t.Fatal("PostgreSQL recommendation discovery rollback is missing its data-loss guard")
	}
}

func TestPostgresEpisodeMetadataMigrationIsAdditiveKeyedAndLossGuarded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000026_episode_metadata.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000026_episode_metadata.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"CREATE TABLE tmdb_tv_series(",
		"CREATE TABLE tmdb_tv_seasons(",
		"PRIMARY KEY(tmdb_id, season_number, language)",
		"CREATE TABLE tmdb_tv_episodes(",
		"PRIMARY KEY(tmdb_id, season_number, language, episode_number)",
		"REFERENCES tmdb_tv_seasons(tmdb_id, season_number, language) ON DELETE CASCADE",
		"CREATE TABLE episode_tmdb_links(",
		"episode_id TEXT PRIMARY KEY REFERENCES episodes(id) ON DELETE CASCADE",
		"match_method IN ('DIRECT', 'ABSOLUTE', 'YEAR_SEASON', 'SPECIAL')",
		"confidence > 0 AND confidence <= 1",
		"episode_tmdb_links_series_season",
		"CREATE TABLE episode_metadata_backfill(",
		"expires_at > fetched_at",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL episode metadata migration is missing %q", required)
		}
	}
	// Provider rows stay untouched: TMDB values live only in the new tables.
	for _, forbidden := range []string{"ALTER TABLE episodes", "UPDATE episodes", "DROP TABLE episodes"} {
		if strings.Contains(string(up), forbidden) {
			t.Errorf("PostgreSQL episode metadata migration must not contain %q", forbidden)
		}
	}
	if !strings.Contains(string(down), "refusing to discard cached TMDB episode metadata") {
		t.Fatal("PostgreSQL episode metadata rollback is missing its data-loss guard")
	}
	mirrored := false
	for _, migration := range mainSchemaMigrations {
		mirrored = mirrored || migration.Name == "episode_metadata"
	}
	if !mirrored {
		t.Fatal("SQLite fixture schema does not mirror PostgreSQL migration 000026")
	}
}

func TestSchemaMigrationsAdoptUnversionedMainAndArchiveDatabases(t *testing.T) {
	dir := t.TempDir()
	mainPath := filepath.Join(dir, "catalog.db")
	archivePath := filepath.Join(dir, "catalog.archive.db")

	mainDB := openMigrationTestDB(t, mainPath)
	if _, err := mainDB.Exec(schemaSQL); err != nil {
		t.Fatal(err)
	}
	if _, err := mainDB.Exec(`INSERT INTO sync_runs(started_at, finished_at, status, message) VALUES(1, 2, 'succeeded', 'legacy')`); err != nil {
		t.Fatal(err)
	}
	if err := mainDB.Close(); err != nil {
		t.Fatal(err)
	}

	archiveDB := openMigrationTestDB(t, archivePath)
	if _, err := archiveDB.Exec(archiveSchemaSQL); err != nil {
		t.Fatal(err)
	}
	if _, err := archiveDB.Exec(`INSERT INTO archive_deliveries(delivery_key, delivered_at) VALUES('legacy', 1)`); err != nil {
		t.Fatal(err)
	}
	if err := archiveDB.Close(); err != nil {
		t.Fatal(err)
	}

	store, err := openSQLiteTestStore(mainPath, archivePath)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	if len(migrationLedgerRows(t, store.db)) != len(mainSchemaMigrations) {
		t.Fatal("main database was not fully adopted")
	}
	if len(migrationLedgerRows(t, store.archive)) != len(archiveSchemaMigrations) {
		t.Fatal("archive database was not fully adopted")
	}
	var syncMessage string
	if err := store.db.QueryRow(`SELECT message FROM sync_runs WHERE started_at=1`).Scan(&syncMessage); err != nil || syncMessage != "legacy" {
		t.Fatalf("legacy main data = %q err=%v", syncMessage, err)
	}
	var deliveries int
	if err := store.archive.QueryRow(`SELECT COUNT(*) FROM archive_deliveries WHERE delivery_key='legacy'`).Scan(&deliveries); err != nil || deliveries != 1 {
		t.Fatalf("legacy archive deliveries = %d err=%v", deliveries, err)
	}
}

func TestSchemaMigrationRunsOnlyOnceAfterReopen(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "once.db"))
	defer db.Close()
	migrations := []schemaMigration{{
		Version: 1,
		Name:    "once",
		Up:      `CREATE TABLE once_rows(id INTEGER PRIMARY KEY); INSERT INTO once_rows DEFAULT VALUES;`,
	}}
	if err := applySchemaMigrations(t.Context(), db, migrations); err != nil {
		t.Fatal(err)
	}
	if err := applySchemaMigrations(t.Context(), db, migrations); err != nil {
		t.Fatal(err)
	}
	var rows int
	if err := db.QueryRow(`SELECT COUNT(*) FROM once_rows`).Scan(&rows); err != nil || rows != 1 {
		t.Fatalf("once rows = %d err=%v", rows, err)
	}
}

func TestSchemaMigrationFailureRollsBackDDLAndLedgerRow(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "failure.db"))
	defer db.Close()
	migrations := []schemaMigration{{
		Version: 1,
		Name:    "fails_transactionally",
		Up: `
			CREATE TABLE partial_migration(id INTEGER PRIMARY KEY);
			INSERT INTO table_that_does_not_exist(id) VALUES(1);
		`,
	}}
	if err := applySchemaMigrations(t.Context(), db, migrations); err == nil {
		t.Fatal("migration unexpectedly succeeded")
	}
	if tableExists(t, db, "partial_migration") {
		t.Fatal("failed migration left its table behind")
	}
	var applied int
	if err := db.QueryRow(`SELECT COUNT(*) FROM schema_migrations`).Scan(&applied); err != nil || applied != 0 {
		t.Fatalf("applied rows = %d err=%v", applied, err)
	}
}

func TestSchemaMigrationRejectsChecksumDriftAndUnknownVersion(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "drift.db"))
	defer db.Close()
	migration := schemaMigration{Version: 1, Name: "stable", Up: `CREATE TABLE stable(id INTEGER PRIMARY KEY);`}
	if err := applySchemaMigrations(t.Context(), db, []schemaMigration{migration}); err != nil {
		t.Fatal(err)
	}
	changed := migration
	changed.Up += ` CREATE INDEX stable_id ON stable(id);`
	if err := applySchemaMigrations(t.Context(), db, []schemaMigration{changed}); err == nil || !strings.Contains(err.Error(), "checksum") {
		t.Fatalf("checksum drift error = %v", err)
	}
	if _, err := db.Exec(`INSERT INTO schema_migrations(version, name, checksum, applied_at) VALUES(2, 'future', 'future', 1)`); err != nil {
		t.Fatal(err)
	}
	if err := applySchemaMigrations(t.Context(), db, []schemaMigration{migration}); err == nil || !strings.Contains(err.Error(), "unknown") {
		t.Fatalf("unknown version error = %v", err)
	}
}

func TestSchemaMigrationRejectsLedgerGap(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "gap.db"))
	defer db.Close()
	migrations := []schemaMigration{
		{Version: 1, Name: "one", Up: `CREATE TABLE one(id INTEGER PRIMARY KEY);`},
		{Version: 2, Name: "two", Up: `CREATE TABLE two(id INTEGER PRIMARY KEY);`},
	}
	if _, err := db.Exec(schemaMigrationsTableSQL); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(`INSERT INTO schema_migrations(version, name, checksum, applied_at) VALUES(2, ?, ?, 1)`,
		migrations[1].Name, migrationChecksum(migrations[1])); err != nil {
		t.Fatal(err)
	}
	if err := applySchemaMigrations(t.Context(), db, migrations); err == nil || !strings.Contains(err.Error(), "missing version 1") {
		t.Fatalf("ledger gap error = %v", err)
	}
	if tableExists(t, db, "one") {
		t.Fatal("ledger gap applied an earlier migration")
	}
}

func TestSchemaMigrationRollbackIsLatestOnlyAndTransactional(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "rollback.db"))
	defer db.Close()
	migrations := []schemaMigration{
		{Version: 1, Name: "one", Up: `CREATE TABLE one(id INTEGER PRIMARY KEY);`, Down: `DROP TABLE one;`},
		{Version: 2, Name: "two", Up: `CREATE TABLE two(id INTEGER PRIMARY KEY);`, Down: `DROP TABLE two;`},
	}
	if err := applySchemaMigrations(t.Context(), db, migrations); err != nil {
		t.Fatal(err)
	}
	if err := rollbackSchemaMigration(t.Context(), db, migrations[0]); err == nil || !strings.Contains(err.Error(), "latest") {
		t.Fatalf("out-of-order rollback error = %v", err)
	}

	failingRollback := migrations[1]
	failingRollback.Down = `DROP TABLE two; INSERT INTO table_that_does_not_exist(id) VALUES(1);`
	if err := rollbackSchemaMigration(t.Context(), db, failingRollback); err == nil {
		t.Fatal("failing rollback unexpectedly succeeded")
	}
	if !tableExists(t, db, "two") {
		t.Fatal("failed rollback did not restore table two")
	}
	if len(migrationLedgerRows(t, db)) != 2 {
		t.Fatal("failed rollback removed its ledger row")
	}

	if err := rollbackSchemaMigration(t.Context(), db, migrations[1]); err != nil {
		t.Fatal(err)
	}
	if tableExists(t, db, "two") || !tableExists(t, db, "one") {
		t.Fatalf("tables after rollback: one=%t two=%t", tableExists(t, db, "one"), tableExists(t, db, "two"))
	}
	rows := migrationLedgerRows(t, db)
	if len(rows) != 1 || rows[0].version != 1 {
		t.Fatalf("ledger after rollback = %#v", rows)
	}
	if err := applySchemaMigrations(t.Context(), db, migrations); err != nil {
		t.Fatal(err)
	}
	if !tableExists(t, db, "two") || len(migrationLedgerRows(t, db)) != 2 {
		t.Fatal("rolled-back migration did not reapply")
	}
}

func TestRecommendationSnapshotMigrationAppliesAndRollsBackCleanly(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "snapshot-migration.db"))
	defer db.Close()
	snapshotMigrations := mainSchemaMigrations[:4]
	if err := applySchemaMigrations(t.Context(), db, snapshotMigrations); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{
		"content_works", "catalog_offerings", "recommendation_snapshots",
		"recommendation_snapshot_rows", "recommendation_snapshot_items",
		"recommendation_active_snapshots",
	} {
		if !tableExists(t, db, table) {
			t.Fatalf("snapshot migration did not create %s", table)
		}
	}
	latest := snapshotMigrations[len(snapshotMigrations)-1]
	if latest.Version != 4 {
		t.Fatalf("snapshot migration version = %d, want 4", latest.Version)
	}
	if err := rollbackSchemaMigration(t.Context(), db, latest); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{
		"recommendation_active_snapshots", "recommendation_snapshot_items",
		"recommendation_snapshot_rows", "recommendation_snapshots",
		"catalog_offerings", "content_work_external_identities",
		"content_work_aliases", "content_works",
	} {
		if tableExists(t, db, table) {
			t.Fatalf("snapshot rollback left %s behind", table)
		}
	}
	if len(migrationLedgerRows(t, db)) != 3 {
		t.Fatal("snapshot rollback did not restore the v3 ledger boundary")
	}
}

func TestMetadataPersistenceMigrationRollsBackWithoutCanonicalDataLoss(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "metadata-migration.db"))
	defer db.Close()
	metadataMigrations := mainSchemaMigrations[:5]
	if err := applySchemaMigrations(t.Context(), db, metadataMigrations); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{
		"metadata_facts", "metadata_overrides", "metadata_source_request_windows",
		"metadata_source_stats",
	} {
		if !tableExists(t, db, table) {
			t.Fatalf("metadata migration did not create %s", table)
		}
	}
	latest := metadataMigrations[len(metadataMigrations)-1]
	if latest.Version != 5 {
		t.Fatalf("metadata migration version = %d, want 5", latest.Version)
	}
	if err := rollbackSchemaMigration(t.Context(), db, latest); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{
		"metadata_facts", "metadata_overrides", "metadata_source_request_windows",
		"metadata_source_stats",
	} {
		if tableExists(t, db, table) {
			t.Fatalf("metadata rollback left %s behind", table)
		}
	}
	if !tableExists(t, db, "content_works") || len(migrationLedgerRows(t, db)) != 4 {
		t.Fatal("metadata rollback crossed the v4 canonical snapshot boundary")
	}
}

func TestSnapshotItemCatalogRotationMigrationDropsOnlyLiveCatalogForeignKeys(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "snapshot-rotation-migration.db"))
	defer db.Close()
	rotationMigrations := mainSchemaMigrations[:6]
	if err := applySchemaMigrations(t.Context(), db, rotationMigrations); err != nil {
		t.Fatal(err)
	}
	latest := rotationMigrations[len(rotationMigrations)-1]
	if latest.Version != 6 {
		t.Fatalf("snapshot rotation migration version = %d, want 6", latest.Version)
	}
	if got := snapshotItemForeignKeyTables(t, db); strings.Join(got, ",") != "recommendation_snapshot_rows" {
		t.Fatalf("v6 snapshot item foreign-key tables = %v", got)
	}

	if err := rollbackSchemaMigration(t.Context(), db, latest); err != nil {
		t.Fatal(err)
	}
	if got := snapshotItemForeignKeyTables(t, db); strings.Join(got, ",") !=
		"catalog_offerings,content_works,recommendation_snapshot_rows" {
		t.Fatalf("v5 snapshot item foreign-key tables = %v", got)
	}
	if len(migrationLedgerRows(t, db)) != 5 {
		t.Fatal("snapshot rotation rollback did not restore the v5 ledger boundary")
	}
	if err := applySchemaMigrations(t.Context(), db, rotationMigrations); err != nil {
		t.Fatal(err)
	}
}

func TestIncrementalRecommendationPipelineMigrationRollsBackWithoutSnapshotDataLoss(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "pipeline-migration.db"))
	defer db.Close()
	pipelineMigrations := mainSchemaMigrations[:7]
	if err := applySchemaMigrations(t.Context(), db, pipelineMigrations); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{
		"recommendation_catalog_index_state", "recommendation_pipeline_generations",
		"recommendation_profile_pipeline_state", "recommendation_profile_dirty_events",
	} {
		if !tableExists(t, db, table) {
			t.Fatalf("pipeline migration did not create %s", table)
		}
	}
	latest := pipelineMigrations[len(pipelineMigrations)-1]
	if latest.Version != 7 {
		t.Fatalf("pipeline migration version = %d, want 7", latest.Version)
	}
	if err := rollbackSchemaMigration(t.Context(), db, latest); err != nil {
		t.Fatal(err)
	}
	if tableExists(t, db, "recommendation_pipeline_generations") ||
		!tableExists(t, db, "recommendation_snapshots") ||
		!tableExists(t, db, "metadata_facts") {
		t.Fatal("pipeline rollback crossed the v6 data boundary")
	}
	if len(migrationLedgerRows(t, db)) != 6 {
		t.Fatal("pipeline rollback did not restore the v6 ledger boundary")
	}
	if err := applySchemaMigrations(t.Context(), db, pipelineMigrations); err != nil {
		t.Fatal(err)
	}
	var foreignKeyViolations int
	if err := db.QueryRowContext(t.Context(), `SELECT COUNT(*) FROM pragma_foreign_key_check`).Scan(
		&foreignKeyViolations,
	); err != nil || foreignKeyViolations != 0 {
		t.Fatalf("pipeline migration foreign-key violations = %d err=%v", foreignKeyViolations, err)
	}
}

func TestStatusHealthCountMigrationRollsBackAndReappliesWithoutChangingPriorSchema(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "status-health-migration.db"))
	defer db.Close()
	statusMigrations := mainSchemaMigrations[:9]
	if err := applySchemaMigrations(t.Context(), db, statusMigrations); err != nil {
		t.Fatal(err)
	}
	for _, index := range []string{
		"media_provider_stream_status", "stream_checks_status_media",
		"content_works_exact_identity_ordered",
	} {
		if !indexExists(t, db, index) {
			t.Fatalf("status migration did not create %s", index)
		}
	}
	latest := statusMigrations[len(statusMigrations)-1]
	if latest.Version != 9 {
		t.Fatalf("status migration version = %d, want 9", latest.Version)
	}
	if err := rollbackSchemaMigration(t.Context(), db, latest); err != nil {
		t.Fatal(err)
	}
	for _, index := range []string{
		"media_provider_stream_status", "stream_checks_status_media",
		"content_works_exact_identity_ordered",
	} {
		if indexExists(t, db, index) {
			t.Fatalf("status rollback left %s behind", index)
		}
	}
	if !tableExists(t, db, "interaction_effects") || len(migrationLedgerRows(t, db)) != 8 {
		t.Fatal("status rollback crossed the v8 data boundary")
	}
	if err := applySchemaMigrations(t.Context(), db, statusMigrations); err != nil {
		t.Fatal(err)
	}
	for _, index := range []string{
		"media_provider_stream_status", "stream_checks_status_media",
		"content_works_exact_identity_ordered",
	} {
		if !indexExists(t, db, index) {
			t.Fatalf("status migration did not recreate %s", index)
		}
	}
}

func TestVODDetailCacheAndSubtitlePreferenceMigrationsRollBackWithoutCatalogDataLoss(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "vod-detail-cache-migration.db"))
	defer db.Close()
	if err := applySchemaMigrations(t.Context(), db, mainSchemaMigrations); err != nil {
		t.Fatal(err)
	}
	if !tableExists(t, db, "vod_detail_cache") || !indexExists(t, db, "vod_detail_cache_stale_until") {
		t.Fatal("VOD detail cache migration did not create its bounded cache schema")
	}
	if err := rollbackMainSchemaAfter(t.Context(), db, 12); err != nil {
		t.Fatal(err)
	}
	subtitleMigration := mainSchemaMigrations[11]
	if subtitleMigration.Version != 12 {
		t.Fatalf("subtitle preference migration version = %d, want 12", subtitleMigration.Version)
	}
	for _, table := range []string{"account_subtitle_preferences", "account_subtitle_preference_events"} {
		if !tableExists(t, db, table) {
			t.Fatalf("subtitle preference migration did not create %s", table)
		}
	}
	for _, index := range []string{
		"account_subtitle_preferences_list", "account_subtitle_preferences_event",
		"account_subtitle_preference_events_retention",
	} {
		if !indexExists(t, db, index) {
			t.Fatalf("subtitle preference migration did not create %s", index)
		}
	}
	if err := rollbackSchemaMigration(t.Context(), db, subtitleMigration); err != nil {
		t.Fatal(err)
	}
	if tableExists(t, db, "account_subtitle_preferences") ||
		tableExists(t, db, "account_subtitle_preference_events") ||
		!tableExists(t, db, "account_profiles") || len(migrationLedgerRows(t, db)) != 11 {
		t.Fatal("subtitle preference rollback crossed the v11 account boundary")
	}
	accountMigration := mainSchemaMigrations[10]
	if accountMigration.Version != 11 {
		t.Fatalf("account personalization migration version = %d, want 11", accountMigration.Version)
	}
	if err := rollbackSchemaMigration(t.Context(), db, accountMigration); err != nil {
		t.Fatal(err)
	}
	latest := mainSchemaMigrations[9]
	if latest.Version != 10 {
		t.Fatalf("VOD detail cache migration version = %d, want 10", latest.Version)
	}
	if err := rollbackSchemaMigration(t.Context(), db, latest); err != nil {
		t.Fatal(err)
	}
	if tableExists(t, db, "vod_detail_cache") || !tableExists(t, db, "media") ||
		len(migrationLedgerRows(t, db)) != 9 {
		t.Fatal("VOD detail cache rollback crossed the v9 catalog boundary")
	}
}

type migrationLedgerRow struct {
	version   int
	name      string
	checksum  string
	appliedAt int64
}

func migrationLedgerRows(t *testing.T, db *sql.DB) []migrationLedgerRow {
	t.Helper()
	rows, err := db.Query(`SELECT version, name, checksum, applied_at FROM schema_migrations ORDER BY version`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var result []migrationLedgerRow
	for rows.Next() {
		var row migrationLedgerRow
		if err := rows.Scan(&row.version, &row.name, &row.checksum, &row.appliedAt); err != nil {
			t.Fatal(err)
		}
		result = append(result, row)
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	return result
}

func equalMigrationLedgerRows(left, right []migrationLedgerRow) bool {
	if len(left) != len(right) {
		return false
	}
	for index := range left {
		if left[index] != right[index] {
			return false
		}
	}
	return true
}

func openMigrationTestDB(t *testing.T, path string) *sql.DB {
	t.Helper()
	db, err := sql.Open("sqlite", sqliteDSN(path))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(`PRAGMA foreign_keys=ON`); err != nil {
		db.Close()
		t.Fatal(err)
	}
	return db
}

func tableExists(t *testing.T, db *sql.DB, name string) bool {
	t.Helper()
	var exists int
	if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name=?)`, name).Scan(&exists); err != nil {
		t.Fatal(err)
	}
	return exists != 0
}

func indexExists(t *testing.T, db *sql.DB, name string) bool {
	t.Helper()
	var exists int
	if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='index' AND name=?)`, name).Scan(&exists); err != nil {
		t.Fatal(err)
	}
	return exists != 0
}

func snapshotItemForeignKeyTables(t *testing.T, db *sql.DB) []string {
	t.Helper()
	rows, err := db.Query(`
		SELECT DISTINCT "table"
		FROM pragma_foreign_key_list('recommendation_snapshot_items')
		ORDER BY "table"
	`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var tables []string
	for rows.Next() {
		var table string
		if err := rows.Scan(&table); err != nil {
			t.Fatal(err)
		}
		tables = append(tables, table)
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	return tables
}

func TestPostgresProgressReconcileMarksMigrationIsAdditive(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000027_progress_reconcile_marks.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000027_progress_reconcile_marks.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{"CREATE TABLE progress_reconcile_marks(", "scope_key TEXT PRIMARY KEY", "revision BIGINT NOT NULL"} {
		if !strings.Contains(string(up), required) {
			t.Errorf("progress reconcile marks migration is missing %q", required)
		}
	}
	for _, forbidden := range []string{"ALTER TABLE", "UPDATE ", "DELETE "} {
		if strings.Contains(string(up), forbidden) {
			t.Errorf("progress reconcile marks migration must be additive, found %q", forbidden)
		}
	}
	if strings.TrimSpace(string(down)) != "DROP TABLE progress_reconcile_marks;" {
		t.Errorf("down migration = %q", down)
	}
}

func TestPostgresIdentityEpochChangesMigrationIsAdditive(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000028_identity_epoch_changes.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000028_identity_epoch_changes.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{"CREATE TABLE content_identity_epoch_changes(", "revision BIGINT NOT NULL",
		"content_identity_epoch_changes_revision", "content_identity_epoch_changes_created_at"} {
		if !strings.Contains(string(up), required) {
			t.Errorf("identity epoch changes migration is missing %q", required)
		}
	}
	for _, forbidden := range []string{"ALTER TABLE", "UPDATE ", "DELETE "} {
		if strings.Contains(string(up), forbidden) {
			t.Errorf("identity epoch changes migration must be additive, found %q", forbidden)
		}
	}
	if strings.TrimSpace(string(down)) != "DROP TABLE content_identity_epoch_changes;" {
		t.Errorf("down migration = %q", down)
	}
}

func TestPostgresLiveOffAirMigrationIsAdditive(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000030_live_off_air.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000030_live_off_air.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{"CREATE TABLE live_off_air(", "media_id TEXT PRIMARY KEY",
		"off_air_at BIGINT NOT NULL", "updated_at BIGINT NOT NULL"} {
		if !strings.Contains(string(up), required) {
			t.Errorf("live off-air migration is missing %q", required)
		}
	}
	// The table stores media IDs and times only, never playback URLs.
	for _, forbidden := range []string{"ALTER TABLE", "UPDATE ", "DELETE ", "_url"} {
		if strings.Contains(strings.ToLower(string(up)), strings.ToLower(forbidden)) {
			t.Errorf("live off-air migration must be additive and URL-free, found %q", forbidden)
		}
	}
	if strings.TrimSpace(string(down)) != "DROP TABLE live_off_air;" {
		t.Errorf("down migration = %q", down)
	}
}

func TestPostgresLiveChannelKindsMigrationIsAdditive(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000042_live_channel_kinds.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000042_live_channel_kinds.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{"CREATE TABLE live_channel_kinds(", "media_id TEXT PRIMARY KEY",
		"kind TEXT NOT NULL", "reason TEXT NOT NULL", "updated_at BIGINT NOT NULL"} {
		if !strings.Contains(string(up), required) {
			t.Errorf("live channel kinds migration is missing %q", required)
		}
	}
	for _, kind := range liveChannelKinds {
		if !strings.Contains(string(up), "'"+kind+"'") {
			t.Errorf("live channel kinds migration does not accept kind %q", kind)
		}
	}
	// The table stores media IDs and labels only, never playback URLs.
	for _, forbidden := range []string{"ALTER TABLE", "UPDATE ", "DELETE ", "_url"} {
		if strings.Contains(strings.ToLower(string(up)), strings.ToLower(forbidden)) {
			t.Errorf("live channel kinds migration must be additive and URL-free, found %q", forbidden)
		}
	}
	if strings.TrimSpace(string(down)) != "DROP TABLE live_channel_kinds;" {
		t.Errorf("down migration = %q", down)
	}
}

func TestPostgresMediaGenresMigrationIsAdditive(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000043_media_genres.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000043_media_genres.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{"CREATE TABLE media_genre_state(", "CREATE TABLE media_genres(",
		"PRIMARY KEY(media_id, genre)", "ON media_genres(genre, copy_rank, media_id)", "CREATE TABLE live_channel_genres("} {
		if !strings.Contains(string(up), required) {
			t.Errorf("media genres migration is missing %q", required)
		}
	}
	for _, genre := range mediaGenres {
		if !strings.Contains(string(up), "'"+genre.ID+"'") {
			t.Errorf("media genres migration does not accept genre %q", genre.ID)
		}
	}
	for _, genre := range liveDirectoryGenres {
		if !strings.Contains(string(up), "'"+genre.ID+"'") {
			t.Errorf("live channel genres migration does not accept genre %q", genre.ID)
		}
	}
	// New tables only: existing tables are neither altered nor locked.
	for _, forbidden := range []string{"ALTER TABLE", "UPDATE ", "DELETE ", "_url", "ON media(", "ON metadata_facts("} {
		if strings.Contains(strings.ToLower(string(up)), strings.ToLower(forbidden)) {
			t.Errorf("media genres migration must be additive and URL-free, found %q", forbidden)
		}
	}
	if strings.TrimSpace(string(down)) != "DROP TABLE live_channel_genres;\nDROP TABLE media_genres;\nDROP TABLE media_genre_state;" {
		t.Errorf("down migration = %q", down)
	}
}

func TestPostgresProviderAccountGuideMigrationIsAdditive(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000031_provider_account_guide.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000031_provider_account_guide.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{"CREATE TABLE provider_account_status(", "CREATE TABLE epg_guide_state(",
		"CREATE TABLE epg_guide_programmes(", "PRIMARY KEY(provider_id, generation, channel_key, start_at)"} {
		if !strings.Contains(string(up), required) {
			t.Errorf("provider account/guide migration is missing %q", required)
		}
	}
	for _, forbidden := range []string{"ALTER TABLE", "UPDATE ", "DELETE ", "_url", "password", "username"} {
		if strings.Contains(strings.ToLower(string(up)), strings.ToLower(forbidden)) {
			t.Errorf("provider account/guide migration must be additive and credential-free, found %q", forbidden)
		}
	}
	for _, table := range []string{"epg_guide_programmes", "epg_guide_state", "provider_account_status"} {
		if !strings.Contains(string(down), "DROP TABLE "+table+";") {
			t.Errorf("down migration does not drop %s", table)
		}
	}
}

func TestPostgresMediaTrackObservationMigrationIsAdditiveAndBounded(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000032_media_track_observations.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000032_media_track_observations.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"ADD COLUMN audio_tracks_json TEXT", "ADD COLUMN subtitle_tracks_json TEXT", "ADD COLUMN tracks_observed_at BIGINT",
		"length(audio_tracks_json)<=8192", "jsonb_typeof(audio_tracks_json::jsonb)='array'",
		"length(subtitle_tracks_json)<=8192", "jsonb_typeof(subtitle_tracks_json::jsonb)='array'",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("track observation migration is missing %q", required)
		}
	}
	// NULL is an unknown list, so the columns carry no default and no backfill.
	for _, forbidden := range []string{"DEFAULT", "UPDATE ", "DELETE ", "NOT NULL", "_url"} {
		if strings.Contains(string(up), forbidden) {
			t.Errorf("track observation migration must be additive and nullable, found %q", forbidden)
		}
	}
	for _, column := range []string{"tracks_observed_at", "subtitle_tracks_json", "audio_tracks_json"} {
		if !strings.Contains(string(down), "DROP COLUMN "+column) {
			t.Errorf("down migration does not drop %s", column)
		}
	}
}

func TestPostgresContentIdentityParserVersionMigrationIsAdditive(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000033_content_identity_parser_version.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000033_content_identity_parser_version.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	// An empty version makes the next start re-derive title keys once; the
	// migration itself rewrites nothing.
	if !strings.Contains(string(up), "ADD COLUMN parser_version TEXT NOT NULL DEFAULT ''") {
		t.Fatalf("parser version migration = %s", up)
	}
	for _, forbidden := range []string{"UPDATE ", "DELETE ", "DROP "} {
		if strings.Contains(string(up), forbidden) {
			t.Errorf("parser version migration must be additive, found %q", forbidden)
		}
	}
	if !strings.Contains(string(down), "DROP COLUMN parser_version") {
		t.Fatalf("down migration does not drop parser_version: %s", down)
	}
	mirrored := false
	for _, migration := range mainSchemaMigrations {
		mirrored = mirrored || migration.Name == "content_identity_parser_version"
	}
	if !mirrored {
		t.Fatal("SQLite fixture schema does not mirror the parser version migration")
	}
}
