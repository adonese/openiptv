package sqlitemigrate

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/url"
	"os"
)

func openSQLiteSnapshot(ctx context.Context, path string, validateIntegrity bool) (*sql.DB, int64, int, string, error) {
	info, err := os.Lstat(path)
	if err != nil {
		return nil, 0, 0, "", err
	}
	if !info.Mode().IsRegular() {
		return nil, 0, 0, "", errors.New("SQLite snapshot must be a regular file, not a symlink or device")
	}
	db, err := openImmutableSQLite(path)
	if err != nil {
		return nil, 0, 0, "", err
	}
	var version int
	if validateIntegrity {
		version, err = validateOpenSQLiteSnapshot(ctx, db)
	} else {
		version, err = sqliteMigrationVersion(ctx, db)
	}
	if err != nil {
		_ = db.Close()
		return nil, 0, 0, "", err
	}
	digest, err := sha256File(path)
	if err != nil {
		_ = db.Close()
		return nil, 0, 0, "", err
	}
	return db, info.Size(), version, digest, nil
}

func inspectSQLiteSnapshot(ctx context.Context, path string) (int64, int, error) {
	info, err := os.Lstat(path)
	if err != nil {
		return 0, 0, err
	}
	if !info.Mode().IsRegular() {
		return 0, 0, errors.New("SQLite snapshot must be a regular file, not a symlink or device")
	}
	db, err := openImmutableSQLite(path)
	if err != nil {
		return 0, 0, err
	}
	defer db.Close()
	version, err := validateOpenSQLiteSnapshot(ctx, db)
	return info.Size(), version, err
}

func openImmutableSQLite(path string) (*sql.DB, error) {
	dsn := url.URL{Scheme: "file", Path: path}
	query := dsn.Query()
	query.Set("mode", "ro")
	query.Set("immutable", "1")
	query.Add("_pragma", "query_only(1)")
	dsn.RawQuery = query.Encode()
	db, err := sql.Open("sqlite", dsn.String())
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)
	return db, nil
}

func validateOpenSQLiteSnapshot(ctx context.Context, db *sql.DB) (int, error) {
	var quickCheck string
	if err := db.QueryRowContext(ctx, `PRAGMA quick_check`).Scan(&quickCheck); err != nil {
		return 0, fmt.Errorf("SQLite quick_check: %w", err)
	}
	if quickCheck != "ok" {
		return 0, fmt.Errorf("SQLite quick_check failed: %s", quickCheck)
	}
	rows, err := db.QueryContext(ctx, `PRAGMA foreign_key_check`)
	if err != nil {
		return 0, fmt.Errorf("SQLite foreign_key_check: %w", err)
	}
	if rows.Next() {
		var table string
		var rowID any
		var parent string
		var foreignKey int
		_ = rows.Scan(&table, &rowID, &parent, &foreignKey)
		_ = rows.Close()
		return 0, fmt.Errorf("SQLite foreign_key_check failed at table %q", table)
	}
	if err := rows.Close(); err != nil {
		return 0, err
	}
	return sqliteMigrationVersion(ctx, db)
}

func sqliteMigrationVersion(ctx context.Context, db *sql.DB) (int, error) {
	var hasLedger int
	if err := db.QueryRowContext(ctx, `
		SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='schema_migrations'
	`).Scan(&hasLedger); err != nil {
		return 0, err
	}
	if hasLedger == 0 {
		return 0, errors.New("SQLite snapshot has no schema_migrations ledger")
	}
	var version int
	if err := db.QueryRowContext(ctx, `SELECT COALESCE(MAX(version), 0) FROM schema_migrations`).Scan(&version); err != nil {
		return 0, err
	}
	return version, nil
}

func sqliteTableExists(ctx context.Context, tx *sql.Tx, table string) (bool, error) {
	var count int
	if err := tx.QueryRowContext(ctx, `
		SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?
	`, table).Scan(&count); err != nil {
		return false, err
	}
	return count == 1, nil
}

func sqliteTableColumns(ctx context.Context, tx *sql.Tx, table string) ([]string, error) {
	rows, err := tx.QueryContext(ctx, `PRAGMA table_info(`+quoteSQLiteIdentifier(table)+`)`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var columns []string
	for rows.Next() {
		var cid int
		var name, typ string
		var notNull, primaryKey int
		var defaultValue any
		if err := rows.Scan(&cid, &name, &typ, &notNull, &defaultValue, &primaryKey); err != nil {
			return nil, err
		}
		columns = append(columns, name)
	}
	return columns, rows.Err()
}

func sha256File(path string) (string, error) {
	file, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer file.Close()
	hash := sha256.New()
	if _, err := io.Copy(hash, file); err != nil {
		return "", err
	}
	return hex.EncodeToString(hash.Sum(nil)), nil
}

func quoteSQLiteIdentifier(value string) string {
	result := `"`
	for _, character := range value {
		if character == '"' {
			result += `""`
		} else {
			result += string(character)
		}
	}
	return result + `"`
}
