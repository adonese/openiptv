package migrations

import (
	"context"
	"database/sql"
	"embed"
	"errors"
	"fmt"
	"io/fs"
	"time"

	"github.com/golang-migrate/migrate/v4"
	postgresmigrate "github.com/golang-migrate/migrate/v4/database/postgres"
	"github.com/golang-migrate/migrate/v4/source/iofs"
)

const (
	Main    = "postgres/main"
	Archive = "postgres/archive"
)

// Files is exported so the migration executable and operator checks use the
// exact same versioned SQL embedded in the serving binary.
//
//go:embed postgres/main/*.sql postgres/archive/*.sql
var Files embed.FS

// Apply upgrades one PostgreSQL database with golang-migrate. The migrator is
// deliberately attached to a dedicated *sql.Conn: golang-migrate closes its
// database driver on completion, and must never close the application's pool.
func Apply(ctx context.Context, db *sql.DB, directory string) error {
	migrationFS, err := fs.Sub(Files, directory)
	if err != nil {
		return fmt.Errorf("open PostgreSQL migration files: %w", err)
	}
	source, err := iofs.New(migrationFS, ".")
	if err != nil {
		return fmt.Errorf("create PostgreSQL migration source: %w", err)
	}
	connection, err := db.Conn(ctx)
	if err != nil {
		_ = source.Close()
		return fmt.Errorf("reserve PostgreSQL migration connection: %w", err)
	}
	var databaseName string
	if err := connection.QueryRowContext(ctx, `SELECT current_database()`).Scan(&databaseName); err != nil {
		_ = connection.Close()
		_ = source.Close()
		return fmt.Errorf("read PostgreSQL database name: %w", err)
	}
	database, err := postgresmigrate.WithConnection(ctx, connection, &postgresmigrate.Config{
		DatabaseName:     databaseName,
		MigrationsTable:  "schema_migrations",
		StatementTimeout: 30 * time.Minute,
	})
	if err != nil {
		_ = connection.Close()
		_ = source.Close()
		return fmt.Errorf("create PostgreSQL migration driver: %w", err)
	}
	runner, err := migrate.NewWithInstance("iofs", source, databaseName, database)
	if err != nil {
		_ = database.Close()
		_ = source.Close()
		return fmt.Errorf("create PostgreSQL migration runner: %w", err)
	}
	runner.LockTimeout = 30 * time.Second
	migrationErr := runner.Up()
	sourceErr, databaseErr := runner.Close()
	if migrationErr != nil && !errors.Is(migrationErr, migrate.ErrNoChange) {
		return fmt.Errorf("apply PostgreSQL migrations: %w", migrationErr)
	}
	if sourceErr != nil {
		return fmt.Errorf("close PostgreSQL migration source: %w", sourceErr)
	}
	if databaseErr != nil {
		return fmt.Errorf("close PostgreSQL migration connection: %w", databaseErr)
	}
	return nil
}
