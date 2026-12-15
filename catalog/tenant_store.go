package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strings"
	"time"

	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

var tenantSchemaPattern = regexp.MustCompile(`^tenant_[a-f0-9]{48}(_archive)?$`)

// Namespace identifiers contain only a digest of verified account/provider
// identity, never a username, endpoint, credential, or client-supplied SQL.
func tenantSchemaName(subject, providerID string) (string, error) {
	if err := validateCatalogSubject(subject); err != nil {
		return "", err
	}
	if strings.TrimSpace(providerID) != providerID || providerID == "" || len(providerID) > 512 || strings.ContainsRune(providerID, 0) {
		return "", errors.New("invalid account provider identity")
	}
	digest := sha256.Sum256([]byte(subject + "\x00" + providerID))
	return "tenant_" + hex.EncodeToString(digest[:24]), nil
}

func tenantDatabaseURL(databaseURL, schema string) (string, error) {
	if !tenantSchemaPattern.MatchString(schema) {
		return "", errors.New("invalid tenant schema")
	}
	parsed, err := url.Parse(databaseURL)
	if err != nil || (parsed.Scheme != "postgres" && parsed.Scheme != "postgresql") || strings.Trim(parsed.Path, "/") == "" {
		return "", errors.New("invalid tenant database configuration")
	}
	values := parsed.Query()
	// Do not append public: any missing tenant relation must fail closed instead
	// of finding the old operator's catalog, queues, or personal data.
	values.Set("search_path", schema)
	parsed.RawQuery = values.Encode()
	return parsed.String(), nil
}

func openTenantStore(ctx context.Context, cfg Config, rootStore *Store, subject, providerID string) (*Store, string, error) {
	if rootStore == nil || rootStore.db == nil {
		return nil, "", errors.New("tenant provisioning store is unavailable")
	}
	schema, err := tenantSchemaName(subject, providerID)
	if err != nil {
		return nil, "", err
	}
	databaseURL, err := tenantDatabaseURL(cfg.DatabaseURL, schema)
	if err != nil {
		return nil, "", err
	}
	if _, err := rootStore.db.ExecContext(ctx, `CREATE SCHEMA IF NOT EXISTS "`+schema+`"`); err != nil {
		return nil, "", fmt.Errorf("provision account catalog namespace: %w", err)
	}
	db, err := openPostgresDatabase(databaseURL, "openiptv-account-catalog", 4, 1)
	if err != nil {
		return nil, "", err
	}
	store := &Store{db: db}
	succeeded := false
	defer func() {
		if !succeeded {
			_ = store.Close()
		}
	}()
	if err := verifyTenantNamespace(ctx, db, schema); err != nil {
		return nil, "", err
	}
	if cfg.ArchiveDatabaseURL != "" {
		if rootStore.archive == nil {
			return nil, "", errors.New("tenant archive provisioning store is unavailable")
		}
		archiveSchema := schema + "_archive"
		archiveURL, err := tenantDatabaseURL(cfg.ArchiveDatabaseURL, archiveSchema)
		if err != nil {
			return nil, "", err
		}
		if _, err := rootStore.archive.ExecContext(ctx, `CREATE SCHEMA IF NOT EXISTS "`+archiveSchema+`"`); err != nil {
			return nil, "", fmt.Errorf("provision account archive namespace: %w", err)
		}
		store.archive, err = openPostgresDatabase(archiveURL, "openiptv-account-archive", 2, 1)
		if err != nil {
			return nil, "", err
		}
		if err := verifyTenantNamespace(ctx, store.archive, archiveSchema); err != nil {
			return nil, "", err
		}
	}
	initCtx, cancel := context.WithTimeout(ctx, 10*time.Minute)
	defer cancel()
	// The per-schema migration ledger and PostgreSQL migration advisory lock are
	// derived from CURRENT_SCHEMA(), so tenants never share either one.
	if err := dbmigrations.Apply(initCtx, store.db, dbmigrations.Main); err != nil {
		return nil, "", err
	}
	if store.archive != nil {
		if err := dbmigrations.Apply(initCtx, store.archive, dbmigrations.Archive); err != nil {
			return nil, "", err
		}
	}
	if err := store.repairInterruptedSyncs(initCtx); err != nil {
		return nil, "", err
	}
	if err := store.ensureContentIdentities(initCtx); err != nil {
		return nil, "", fmt.Errorf("backfill tenant playback identities: %w", err)
	}
	if _, err := store.RecoverExpiredWorkflowLeases(initCtx, time.Now().UTC()); err != nil {
		return nil, "", err
	}
	if err := store.cleanupAllCatalogStages(initCtx); err != nil {
		return nil, "", err
	}
	if store.archive != nil {
		if err := store.drainArchiveOutbox(initCtx); err != nil {
			return nil, "", err
		}
	}
	succeeded = true
	return store, schema, nil
}

func verifyTenantNamespace(ctx context.Context, db *sql.DB, expected string) error {
	var schema, searchPath string
	if err := db.QueryRowContext(ctx, `SELECT current_schema(), current_setting('search_path')`).Scan(&schema, &searchPath); err != nil {
		return err
	}
	if schema != expected || searchPath != expected {
		return errors.New("account catalog database namespace mismatch")
	}
	return nil
}

func (s *Store) managedSourceRevision(ctx context.Context) (int64, error) {
	var revision int64
	err := s.db.QueryRowContext(ctx, `SELECT completed_revision FROM managed_catalog_source_state WHERE id=1`).Scan(&revision)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, nil
	}
	return revision, err
}

// Revision is supplied by the authenticated account provider record. Persist
// only that nonsecret counter, never hashes of IPTV usernames or passwords.
func (s *Store) completeManagedSourceRevision(ctx context.Context, revision int64, invalidate bool) error {
	if revision <= 0 {
		return errors.New("managed source revision must be positive")
	}
	if invalidate {
		if err := s.ensureContentIdentities(ctx); err != nil {
			return err
		}
	}
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		result, err := tx.ExecContext(ctx, `
			INSERT INTO managed_catalog_source_state(id, completed_revision, updated_at)
			VALUES(1, ?, ?)
			ON CONFLICT(id) DO UPDATE SET completed_revision=excluded.completed_revision,
				updated_at=CASE WHEN excluded.completed_revision>managed_catalog_source_state.completed_revision
					THEN excluded.updated_at ELSE managed_catalog_source_state.updated_at END
			WHERE excluded.completed_revision>=managed_catalog_source_state.completed_revision
		`, revision, time.Now().UTC().UnixMilli())
		if err != nil {
			return err
		}
		changed, err := result.RowsAffected()
		if err != nil {
			return err
		}
		if changed != 1 {
			return errors.New("managed source revision was superseded")
		}
		if !invalidate {
			return nil
		}
		// Series source hashes do not contain credentials, so a successful list
		// refresh alone cannot invalidate cached episode stream URLs. Clear all
		// endpoint-dependent caches before publishing revision readiness.
		for _, table := range []string{
			"stream_probe_jobs", "stream_probe_series_requests", "technical_info_refresh_queue",
			"episode_cache", "episodes", "vod_detail_cache", "stream_checks", "media_segments", "profile_offer_health",
		} {
			if _, err := tx.ExecContext(ctx, "DELETE FROM "+table); err != nil {
				return err
			}
		}
		_, err = tx.ExecContext(ctx, `UPDATE catalog_offerings SET last_playback_success_at=NULL,
			last_playback_failure_at=NULL, consecutive_playback_failures=0`)
		return err
	})
}
