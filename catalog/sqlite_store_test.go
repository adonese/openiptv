package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

const sqliteConnectionPragmas = "_pragma=busy_timeout%2810000%29&_pragma=foreign_keys%281%29"

const (
	mainSQLiteSynchronousPragma    = "&_pragma=synchronous%28NORMAL%29"
	archiveSQLiteSynchronousPragma = "&_pragma=synchronous%28FULL%29"
)

func sqliteDSN(path string) string {
	return sqliteDSNWithPragmas(path, mainSQLiteSynchronousPragma)
}

func archiveSQLiteDSN(path string) string {
	return sqliteDSNWithPragmas(path, archiveSQLiteSynchronousPragma)
}

func sqliteDSNWithPragmas(path string, connectionPragmas string) string {
	separator := "?"
	if strings.Contains(path, "?") {
		separator = "&"
	}
	return path + separator + sqliteConnectionPragmas + connectionPragmas
}

// openSQLiteTestStore exists only for legacy behavior fixtures. Production
// storage construction is PostgreSQL-only; the SQLite migration command has
// its own reader package and does not call this helper.
func openSQLiteTestStore(path string, archivePath string) (*Store, error) {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil && filepath.Dir(path) != "." {
		return nil, err
	}
	db, err := sql.Open("sqlite", sqliteDSN(path))
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(8)
	db.SetMaxIdleConns(8)
	var archive *sql.DB
	if archivePath != "" {
		if err := os.MkdirAll(filepath.Dir(archivePath), 0o755); err != nil && filepath.Dir(archivePath) != "." {
			_ = db.Close()
			return nil, err
		}
		archive, err = sql.Open("sqlite", archiveSQLiteDSN(archivePath))
		if err != nil {
			_ = db.Close()
			return nil, err
		}
		archive.SetMaxOpenConns(2)
		archive.SetMaxIdleConns(2)
	}
	store := &Store{db: db, archive: archive}
	store.searchForTest = func(query string) mediaSearchPlan { return parseMediaSearch(query) }
	store.claimWorkflowJobForTest = store.claimWorkflowJobSQLiteTest
	if err := store.initSQLiteTestStore(context.Background()); err != nil {
		_ = db.Close()
		if archive != nil {
			_ = archive.Close()
		}
		return nil, err
	}
	return store, nil
}

func (s *Store) initSQLiteTestStore(ctx context.Context) error {
	for _, pragma := range []string{
		"PRAGMA foreign_keys=ON",
		"PRAGMA journal_mode=WAL",
		"PRAGMA synchronous=NORMAL",
		"PRAGMA busy_timeout=10000",
	} {
		if _, err := s.db.ExecContext(ctx, pragma); err != nil {
			return err
		}
	}
	if err := applySchemaMigrations(ctx, s.db, mainSchemaMigrations); err != nil {
		return err
	}
	if recovered, err := s.RecoverExpiredWorkflowLeases(ctx, time.Now().UTC()); err != nil {
		return fmt.Errorf("recover expired workflow leases: %w", err)
	} else if recovered > 0 {
		log.Printf("expired workflow leases recovered count=%d", recovered)
	}
	if err := s.repairInterruptedSyncs(ctx); err != nil {
		return err
	}
	if err := s.ensureContentIdentities(ctx); err != nil {
		return err
	}
	if err := s.refreshContentIdentitiesForParser(ctx); err != nil {
		return err
	}
	if s.archive != nil {
		for _, pragma := range []string{
			"PRAGMA foreign_keys=ON",
			"PRAGMA journal_mode=WAL",
			"PRAGMA synchronous=FULL",
			"PRAGMA busy_timeout=10000",
		} {
			if _, err := s.archive.ExecContext(ctx, pragma); err != nil {
				return err
			}
		}
		if err := applySchemaMigrations(ctx, s.archive, archiveSchemaMigrations); err != nil {
			return err
		}
		if err := s.drainArchiveOutbox(ctx); err != nil {
			return err
		}
	}
	return s.cleanupAllCatalogStages(ctx)
}

func (s *Store) claimWorkflowJobSQLiteTest(
	ctx context.Context,
	owner string,
	sources []string,
	leaseDuration time.Duration,
	now time.Time,
) (*WorkflowJob, error) {
	owner = strings.TrimSpace(owner)
	if owner == "" {
		return nil, errors.New("lease owner is required")
	}
	if leaseDuration <= 0 {
		return nil, errors.New("lease duration must be positive")
	}
	now = now.UTC().Truncate(time.Millisecond)
	leaseExpires := now.Add(leaseDuration).UTC().Truncate(time.Millisecond)
	leaseToken, err := newWorkflowLeaseToken()
	if err != nil {
		return nil, fmt.Errorf("create workflow lease token: %w", err)
	}
	cleanSources := make([]string, 0, len(sources))
	for _, source := range sources {
		if source = strings.TrimSpace(source); source != "" {
			cleanSources = append(cleanSources, source)
		}
	}
	query := `
		UPDATE workflow_jobs
		SET state='LEASED', lease_owner=?, lease_token=?, lease_generation=lease_generation+1,
			lease_expires_at=?, attempt_count=attempt_count+1, updated_at=?
		WHERE id=(
			SELECT id FROM workflow_jobs
			WHERE state IN ('PENDING', 'RETRY_WAIT') AND run_after<=?`
	args := []any{owner, leaseToken, leaseExpires.UnixMilli(), now.UnixMilli(), now.UnixMilli()}
	if len(cleanSources) > 0 {
		query += ` AND source IN (` + strings.TrimSuffix(strings.Repeat("?,", len(cleanSources)), ",") + `)`
		for _, source := range cleanSources {
			args = append(args, source)
		}
	}
	query += ` ORDER BY run_after, id LIMIT 1
		)
		RETURNING ` + workflowJobColumns
	job, err := scanWorkflowJob(s.db.QueryRowContext(ctx, query, args...))
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &job, nil
}
