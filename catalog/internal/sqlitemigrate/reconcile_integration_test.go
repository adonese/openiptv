package sqlitemigrate

import (
	"context"
	"database/sql"
	"flag"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

var postgresMigrationIntegrationURL = flag.String(
	"postgres-migration-integration-url", "", "explicit disposable PostgreSQL migration rehearsal URL",
)

func TestReconcilePostgresDeltaOrderingAndIdempotence(t *testing.T) {
	if *postgresMigrationIntegrationURL == "" {
		t.Skip("PostgreSQL migration integration URL was not supplied")
	}
	const databaseName = "iptv_catalog_migration_rehearsal"
	resetMigrationRehearsal(t, *postgresMigrationIntegrationURL, databaseName)

	snapshot := writeMigrationFixture(t, true)
	spec := MainSpec(snapshot, *postgresMigrationIntegrationURL, databaseName)
	first, err := Reconcile(t.Context(), spec, nil)
	if err != nil {
		t.Fatal(err)
	}
	assertTableDelta(t, first, "providers", 1, 1, 0)
	assertTableDelta(t, first, "categories", 1, 1, 0)
	assertTableDelta(t, first, "media", 1, 1, 0)
	assertTableDelta(t, first, "stream_checks", 1, 1, 0)

	target, err := sql.Open("pgx", *postgresMigrationIntegrationURL)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = target.Close() })
	assertDerivedCatalogCounts(t, target, 1, 1)
	if _, err := target.ExecContext(t.Context(), `UPDATE providers SET name='drifted' WHERE id=1`); err != nil {
		t.Fatal(err)
	}
	if _, err := target.ExecContext(t.Context(), `
		INSERT INTO categories(id, provider_id, remote_id, type, name, updated_at)
		VALUES(2, 1, 'extra', 'LIVE', 'Extra', 2)
	`); err != nil {
		t.Fatal(err)
	}

	second, err := Reconcile(t.Context(), spec, nil)
	if err != nil {
		t.Fatal(err)
	}
	assertTableDelta(t, second, "providers", 1, 1, 0)
	assertTableDelta(t, second, "categories", 1, 0, 1)

	third, err := Reconcile(t.Context(), spec, nil)
	if err != nil {
		t.Fatal(err)
	}
	assertTableDelta(t, third, "providers", 1, 0, 0)
	assertTableDelta(t, third, "categories", 1, 0, 0)
	assertDerivedCatalogCounts(t, target, 1, 1)

	emptySnapshot := writeMigrationFixture(t, false)
	emptySpec := MainSpec(emptySnapshot, *postgresMigrationIntegrationURL, databaseName)
	fourth, err := Reconcile(t.Context(), emptySpec, nil)
	if err != nil {
		t.Fatal(err)
	}
	assertTableDelta(t, fourth, "categories", 0, 0, 1)
	assertTableDelta(t, fourth, "stream_checks", 0, 0, 1)
	assertTableDelta(t, fourth, "media", 0, 0, 1)
	assertTableDelta(t, fourth, "providers", 0, 0, 1)
	assertDerivedCatalogCounts(t, target, 0, 0)
}

func TestReconcileRefusesWrongDatabaseBeforeApplyingSchema(t *testing.T) {
	if *postgresMigrationIntegrationURL == "" {
		t.Skip("PostgreSQL migration integration URL was not supplied")
	}
	const databaseName = "iptv_catalog_migration_rehearsal"
	resetMigrationRehearsal(t, *postgresMigrationIntegrationURL, databaseName)

	spec := MainSpec(writeMigrationFixture(t, false), *postgresMigrationIntegrationURL, "wrong_database")
	if _, err := Reconcile(t.Context(), spec, nil); err == nil || !strings.Contains(err.Error(), "refusing target database") {
		t.Fatalf("wrong-database reconciliation error = %v", err)
	}
	db, err := sql.Open("pgx", *postgresMigrationIntegrationURL)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var tables int
	if err := db.QueryRowContext(t.Context(),
		`SELECT COUNT(*) FROM pg_tables WHERE schemaname='public'`,
	).Scan(&tables); err != nil {
		t.Fatal(err)
	}
	if tables != 0 {
		t.Fatalf("wrong-database attempt created %d public tables", tables)
	}
}

func resetMigrationRehearsal(t *testing.T, databaseURL, wantName string) {
	t.Helper()
	db, err := sql.Open("pgx", databaseURL)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	var gotName string
	if err := db.QueryRowContext(ctx, `SELECT current_database()`).Scan(&gotName); err != nil {
		t.Fatal(err)
	}
	if gotName != wantName {
		t.Fatalf("refusing to reset database %q; want %q", gotName, wantName)
	}
	if _, err := db.ExecContext(ctx, `DROP SCHEMA public CASCADE`); err != nil {
		t.Fatal(err)
	}
	if _, err := db.ExecContext(ctx, `CREATE SCHEMA public`); err != nil {
		t.Fatal(err)
	}
}

func writeMigrationFixture(t *testing.T, populated bool) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "catalog.db")
	db, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(`
		PRAGMA foreign_keys=ON;
		CREATE TABLE schema_migrations(version INTEGER PRIMARY KEY, dirty INTEGER NOT NULL);
		INSERT INTO schema_migrations(version, dirty) VALUES(9, 0);
		CREATE TABLE providers(
			id INTEGER PRIMARY KEY,
			name TEXT NOT NULL,
			type TEXT NOT NULL,
			base_url TEXT NOT NULL,
			created_at INTEGER NOT NULL,
			updated_at INTEGER NOT NULL
		);
		CREATE TABLE categories(
			id INTEGER PRIMARY KEY,
			provider_id INTEGER NOT NULL REFERENCES providers(id) ON DELETE CASCADE,
			remote_id TEXT NOT NULL,
			type TEXT NOT NULL,
			name TEXT NOT NULL,
			updated_at INTEGER NOT NULL
		);
		CREATE TABLE media(
			id TEXT PRIMARY KEY,
			provider_id INTEGER NOT NULL REFERENCES providers(id) ON DELETE CASCADE,
			remote_id TEXT NOT NULL,
			type TEXT NOT NULL,
			name TEXT NOT NULL,
			stream_url TEXT NOT NULL DEFAULT '',
			created_at INTEGER NOT NULL,
			updated_at INTEGER NOT NULL,
			last_seen_at INTEGER NOT NULL
		);
		CREATE TABLE stream_checks(
			media_id TEXT PRIMARY KEY REFERENCES media(id) ON DELETE CASCADE,
			status TEXT NOT NULL DEFAULT 'unknown'
		);
	`)
	if err != nil {
		_ = db.Close()
		t.Fatal(err)
	}
	if populated {
		if _, err := db.Exec(`
			INSERT INTO providers(id, name, type, base_url, created_at, updated_at)
			VALUES(1, 'fixture', 'XTREAM', 'https://provider.invalid', 1, 1);
			INSERT INTO categories(id, provider_id, remote_id, type, name, updated_at)
			VALUES(1, 1, 'one', 'LIVE', 'One', 1);
			INSERT INTO media(
				id, provider_id, remote_id, type, name, stream_url, created_at, updated_at, last_seen_at
			) VALUES('movie:one', 1, 'one', 'MOVIE', 'One', 'https://stream.invalid/one', 1, 1, 1);
			INSERT INTO stream_checks(media_id, status) VALUES('movie:one', 'warning');
		`); err != nil {
			_ = db.Close()
			t.Fatal(err)
		}
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	return path
}

func assertDerivedCatalogCounts(t *testing.T, db *sql.DB, movies, warnings int64) {
	t.Helper()
	var gotMovies, gotWarnings int64
	if err := db.QueryRowContext(t.Context(), `
		SELECT
			COALESCE(MAX(item_count) FILTER (WHERE dimension='media_type' AND value='MOVIE'), 0),
			COALESCE(MAX(item_count) FILTER (WHERE dimension='health' AND value='warning'), 0)
		FROM catalog_status_counts
		WHERE provider_id=1
	`).Scan(&gotMovies, &gotWarnings); err != nil {
		t.Fatal(err)
	}
	if gotMovies != movies || gotWarnings != warnings {
		t.Fatalf(
			"derived catalog counts movies=%d warnings=%d, want movies=%d warnings=%d",
			gotMovies, gotWarnings, movies, warnings,
		)
	}
}

func assertTableDelta(
	t *testing.T,
	report DatabaseReport,
	name string,
	sourceRows, changedRows, deletedRows int64,
) {
	t.Helper()
	for _, table := range report.Tables {
		if table.Name != name {
			continue
		}
		if table.SourceRows != sourceRows || table.TargetRows != sourceRows ||
			table.InsertedOrUpdatedRows != changedRows || table.DeletedRows != deletedRows ||
			table.SourceSHA256 != table.TargetSHA256 {
			t.Fatalf("table %s report = %#v", name, table)
		}
		return
	}
	t.Fatalf("table %s missing from migration report", name)
}
