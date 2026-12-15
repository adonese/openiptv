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
)

const accountPersonalizationSchemaSQL = `
CREATE TABLE account_profiles(
	subject_id TEXT NOT NULL CHECK(length(subject_id) BETWEEN 1 AND 512),
	profile_id TEXT NOT NULL CHECK(length(profile_id) BETWEEN 1 AND 64),
	storage_profile_id TEXT NOT NULL UNIQUE,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	PRIMARY KEY(subject_id, profile_id),
	FOREIGN KEY(storage_profile_id) REFERENCES profiles(id) ON DELETE RESTRICT
);
CREATE TABLE account_playback_progress(
	subject_id TEXT NOT NULL,
	profile_id TEXT NOT NULL,
	media_id TEXT NOT NULL,
	media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'EPISODE', 'SERIES')),
	parent_series_id TEXT NOT NULL DEFAULT '',
	position_ms INTEGER NOT NULL DEFAULT 0 CHECK(position_ms >= 0),
	duration_ms INTEGER NOT NULL DEFAULT 0 CHECK(duration_ms >= 0),
	completed INTEGER NOT NULL DEFAULT 0 CHECK(completed IN (0, 1)),
	removed INTEGER NOT NULL DEFAULT 0 CHECK(removed IN (0, 1)),
	played_at INTEGER NOT NULL,
	event_id TEXT NOT NULL,
	updated_at INTEGER NOT NULL,
	revision INTEGER NOT NULL DEFAULT 1 CHECK(revision > 0),
	PRIMARY KEY(subject_id, profile_id, media_id),
	FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE TABLE account_playback_events(
	subject_id TEXT NOT NULL,
	profile_id TEXT NOT NULL,
	event_id TEXT NOT NULL,
	media_id TEXT NOT NULL,
	operation TEXT NOT NULL CHECK(operation IN ('UPSERT', 'REMOVE')),
	position_ms INTEGER NOT NULL DEFAULT 0 CHECK(position_ms >= 0),
	duration_ms INTEGER NOT NULL DEFAULT 0 CHECK(duration_ms >= 0),
	completed INTEGER NOT NULL DEFAULT 0 CHECK(completed IN (0, 1)),
	played_at INTEGER NOT NULL,
	client_played_at INTEGER NOT NULL,
	received_at INTEGER NOT NULL,
	PRIMARY KEY(subject_id, profile_id, event_id),
	FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE INDEX account_playback_progress_feed ON account_playback_progress(
	subject_id, profile_id, removed, media_type, completed, played_at DESC, event_id DESC
);
CREATE INDEX account_playback_progress_series_feed ON account_playback_progress(
	subject_id, profile_id, parent_series_id, played_at DESC, event_id DESC
);
CREATE INDEX account_playback_events_retention ON account_playback_events(
	subject_id, profile_id, received_at, event_id
);
CREATE TABLE default_owner_migrations(
	migration_id TEXT PRIMARY KEY CHECK(length(migration_id) BETWEEN 1 AND 128),
	owner_subject TEXT NOT NULL CHECK(length(owner_subject) BETWEEN 1 AND 512),
	phase TEXT NOT NULL CHECK(phase IN (
		'BACKED_UP', 'PROFILE_CLAIMED', 'PROGRESS_COPIED', 'EVENTS_COPIED', 'COMPLETE', 'ROLLED_BACK'
	)),
	source_progress_count INTEGER NOT NULL DEFAULT 0 CHECK(source_progress_count >= 0),
	source_event_count INTEGER NOT NULL DEFAULT 0 CHECK(source_event_count >= 0),
	source_digest TEXT NOT NULL CHECK(length(source_digest) IN (0, 64)),
	started_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	completed_at INTEGER,
	rolled_back_at INTEGER
);
CREATE TABLE default_owner_progress_backup(
	migration_id TEXT NOT NULL,
	media_id TEXT NOT NULL,
	media_type TEXT NOT NULL,
	parent_series_id TEXT NOT NULL,
	position_ms INTEGER NOT NULL,
	duration_ms INTEGER NOT NULL,
	completed INTEGER NOT NULL,
	removed INTEGER NOT NULL,
	played_at INTEGER NOT NULL,
	event_id TEXT NOT NULL,
	updated_at INTEGER NOT NULL,
	revision INTEGER NOT NULL,
	PRIMARY KEY(migration_id, media_id),
	FOREIGN KEY(migration_id) REFERENCES default_owner_migrations(migration_id) ON DELETE CASCADE
);
CREATE TABLE default_owner_event_backup(
	migration_id TEXT NOT NULL,
	event_id TEXT NOT NULL,
	media_id TEXT NOT NULL,
	operation TEXT NOT NULL,
	position_ms INTEGER NOT NULL,
	duration_ms INTEGER NOT NULL,
	completed INTEGER NOT NULL,
	played_at INTEGER NOT NULL,
	client_played_at INTEGER NOT NULL,
	received_at INTEGER NOT NULL,
	PRIMARY KEY(migration_id, event_id),
	FOREIGN KEY(migration_id) REFERENCES default_owner_migrations(migration_id) ON DELETE CASCADE
);
`

const accountPersonalizationDownSQL = `
DROP TABLE IF EXISTS default_owner_event_backup;
DROP TABLE IF EXISTS default_owner_progress_backup;
DROP TABLE IF EXISTS default_owner_migrations;
DROP INDEX IF EXISTS account_playback_events_retention;
DROP INDEX IF EXISTS account_playback_progress_series_feed;
DROP INDEX IF EXISTS account_playback_progress_feed;
DROP TABLE IF EXISTS account_playback_events;
DROP TABLE IF EXISTS account_playback_progress;
DROP TABLE IF EXISTS account_profiles;
`

type AccountScope struct {
	Subject          string
	ProfileID        string
	StorageProfileID string
	isKids           bool
}

func accountStorageProfileID(subject, profileID string) string {
	digest := sha256.Sum256([]byte(subject + "\x00" + profileID))
	return "acct_" + hex.EncodeToString(digest[:24])
}

func (s *Store) EnsureAccountScope(ctx context.Context, subject string) (AccountScope, error) {
	if err := validateCatalogSubject(subject); err != nil {
		return AccountScope{}, err
	}
	const profileID = defaultProfileID
	var scope AccountScope
	err := s.db.QueryRowContext(ctx, `
		SELECT subject_id, profile_id, storage_profile_id
		FROM account_profiles
		WHERE subject_id=? AND profile_id=?
	`, subject, profileID).Scan(&scope.Subject, &scope.ProfileID, &scope.StorageProfileID)
	if err == nil {
		expected := accountStorageProfileID(subject, profileID)
		if scope.StorageProfileID == expected {
			return scope, nil
		}
		if scope.StorageProfileID == defaultProfileID {
			var claims int
			claimErr := s.db.QueryRowContext(ctx, `
				SELECT COUNT(*) FROM default_owner_migrations
				WHERE owner_subject=? AND phase IN (?,?,?,?)
			`, subject, defaultOwnerPhaseProfileClaimed, defaultOwnerPhaseProgressCopied,
				defaultOwnerPhaseEventsCopied, defaultOwnerPhaseComplete).Scan(&claims)
			if claimErr != nil {
				return AccountScope{}, claimErr
			}
			if claims == 1 {
				return scope, nil
			}
		}
		return AccountScope{}, errors.New("account personalization profile mapping is not backed by an ownership checkpoint")
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return AccountScope{}, err
	}
	var ownershipMigration int
	if err := s.db.QueryRowContext(ctx, `
		SELECT COUNT(*) FROM default_owner_migrations
		WHERE owner_subject=? AND phase<>?
	`, subject, defaultOwnerPhaseRolledBack).Scan(&ownershipMigration); err != nil {
		return AccountScope{}, err
	}
	if ownershipMigration != 0 {
		return AccountScope{}, errors.New("default-owner migration is in progress but its profile claim is not available")
	}

	storageProfileID := accountStorageProfileID(subject, profileID)
	now := time.Now().UTC().Truncate(time.Millisecond).UnixMilli()
	err = withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO profiles(id, name, created_at, updated_at)
			VALUES(?, 'Default', ?, ?)
			ON CONFLICT(id) DO NOTHING
		`, storageProfileID, now, now); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO recommendation_profile_pipeline_state(profile_id, updated_at)
			VALUES(?, ?)
			ON CONFLICT(profile_id) DO NOTHING
		`, storageProfileID, now); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO account_profiles(subject_id, profile_id, storage_profile_id, created_at, updated_at)
			VALUES(?, ?, ?, ?, ?)
			ON CONFLICT(subject_id, profile_id) DO NOTHING
		`, subject, profileID, storageProfileID, now, now); err != nil {
			return err
		}
		return tx.QueryRowContext(ctx, `
			SELECT subject_id, profile_id, storage_profile_id
			FROM account_profiles
			WHERE subject_id=? AND profile_id=?
		`, subject, profileID).Scan(&scope.Subject, &scope.ProfileID, &scope.StorageProfileID)
	})
	if err != nil {
		return AccountScope{}, fmt.Errorf("ensure account personalization scope: %w", err)
	}
	if scope.StorageProfileID != storageProfileID {
		return AccountScope{}, errors.New("account personalization profile mapping is inconsistent")
	}
	return scope, nil
}

func validateAccountScope(scope AccountScope) error {
	if validateCatalogSubject(scope.Subject) != nil || strings.TrimSpace(scope.ProfileID) == "" ||
		strings.TrimSpace(scope.StorageProfileID) == "" {
		return errors.New("account scope is invalid")
	}
	return nil
}

// validateAccountScope verifies the storage profile belongs to the same account.
// In particular, a stale or mixed scope must never direct favorites, interactions,
// or recommendation reads into another account's profile.
func (s *Store) validateAccountScope(ctx context.Context, scope AccountScope) error {
	if err := validateAccountScope(scope); err != nil {
		return err
	}
	var storageProfileID string
	err := s.db.QueryRowContext(ctx, `
		SELECT a.storage_profile_id FROM account_profiles a
		LEFT JOIN account_viewer_profiles v ON v.subject_id=a.subject_id AND v.profile_id=a.profile_id
		WHERE a.subject_id=? AND a.profile_id=? AND v.deleted_at IS NULL
	`, scope.Subject, scope.ProfileID).Scan(&storageProfileID)
	if errors.Is(err, sql.ErrNoRows) || (err == nil && storageProfileID != scope.StorageProfileID) {
		return errors.New("account scope does not match its profile ownership")
	}
	return err
}

// LegacyPersonalizationBlocked makes default-profile ownership exclusive.
// Once a controlled migration has created a checkpoint, Basic compatibility
// stays fail-closed until that migration is explicitly rolled back.
func (s *Store) LegacyPersonalizationBlocked(ctx context.Context) (bool, error) {
	var count int
	err := s.db.QueryRowContext(ctx, `
		SELECT COUNT(*) FROM default_owner_migrations WHERE phase<>?
	`, defaultOwnerPhaseRolledBack).Scan(&count)
	return count > 0, err
}
