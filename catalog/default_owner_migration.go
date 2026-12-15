package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"hash"
	"reflect"
	"regexp"
	"strings"
	"time"
)

const (
	defaultOwnerActionDryRun   = "dry-run"
	defaultOwnerActionApply    = "apply"
	defaultOwnerActionResume   = "resume"
	defaultOwnerActionRollback = "rollback"

	defaultOwnerPhaseBackedUp       = "BACKED_UP"
	defaultOwnerPhaseProfileClaimed = "PROFILE_CLAIMED"
	defaultOwnerPhaseProgressCopied = "PROGRESS_COPIED"
	defaultOwnerPhaseEventsCopied   = "EVENTS_COPIED"
	defaultOwnerPhaseComplete       = "COMPLETE"
	defaultOwnerPhaseRolledBack     = "ROLLED_BACK"
)

var defaultOwnerMigrationIDPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`)

type DefaultOwnerMigrationOptions struct {
	Action                     string
	MigrationID                string
	OwnerSubject               string
	LegacyCompatibilityEnabled bool
	ServiceStoppedConfirmed    bool
}

type DefaultOwnerMigrationResult struct {
	Action             string           `json:"action"`
	DryRun             bool             `json:"dry_run"`
	MigrationID        string           `json:"migration_id,omitempty"`
	OwnerSubjectSHA256 string           `json:"owner_subject_sha256"`
	Phase              string           `json:"phase"`
	ProgressRows       int64            `json:"progress_rows"`
	EventRows          int64            `json:"event_rows"`
	SourceDigest       string           `json:"source_digest"`
	ProfileStateRows   map[string]int64 `json:"profile_state_rows"`
	ProfileStateTotal  int64            `json:"profile_state_total"`
	ClaimStatus        string           `json:"claim_status,omitempty"`
	Warnings           []string         `json:"warnings"`
}

type defaultOwnerJournal struct {
	MigrationID  string
	OwnerSubject string
	Phase        string
	ProgressRows int64
	EventRows    int64
	SourceDigest string
	StartedAt    int64
}

type defaultOwnerProgressRow struct {
	MediaID        string `json:"media_id"`
	MediaType      string `json:"media_type"`
	ParentSeriesID string `json:"parent_series_id"`
	PositionMS     int64  `json:"position_ms"`
	DurationMS     int64  `json:"duration_ms"`
	Completed      int64  `json:"completed"`
	Removed        int64  `json:"removed"`
	PlayedAt       int64  `json:"played_at"`
	EventID        string `json:"event_id"`
	UpdatedAt      int64  `json:"updated_at"`
	Revision       int64  `json:"revision"`
}

type defaultOwnerEventRow struct {
	EventID        string `json:"event_id"`
	MediaID        string `json:"media_id"`
	Operation      string `json:"operation"`
	PositionMS     int64  `json:"position_ms"`
	DurationMS     int64  `json:"duration_ms"`
	Completed      int64  `json:"completed"`
	PlayedAt       int64  `json:"played_at"`
	ClientPlayedAt int64  `json:"client_played_at"`
	ReceivedAt     int64  `json:"received_at"`
}

type defaultOwnerSnapshot struct {
	Progress     []defaultOwnerProgressRow
	Events       []defaultOwnerEventRow
	ProfileState []defaultOwnerProfileStateTable
}

type defaultOwnerProfileStateTable struct {
	Name string  `json:"name"`
	Rows [][]any `json:"rows"`
}

type migrationQueryer interface {
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

func (s *Store) RunDefaultOwnerMigration(ctx context.Context, options DefaultOwnerMigrationOptions) (DefaultOwnerMigrationResult, error) {
	options, err := validateDefaultOwnerMigrationOptions(options)
	if err != nil {
		return DefaultOwnerMigrationResult{}, err
	}

	subjectDigest := sha256.Sum256([]byte(options.OwnerSubject))
	result := DefaultOwnerMigrationResult{
		Action:             options.Action,
		DryRun:             options.Action == defaultOwnerActionDryRun,
		MigrationID:        options.MigrationID,
		OwnerSubjectSHA256: hex.EncodeToString(subjectDigest[:]),
		Warnings: []string{
			"stop every catalog personalization writer before every owner-migration action, including dry-run",
			"take and verify a matched external PostgreSQL backup before opening the store; dry-run startup may apply pending schema migrations",
		},
	}

	switch options.Action {
	case defaultOwnerActionDryRun:
		snapshot, err := loadLegacyDefaultOwnerSnapshot(ctx, s.db)
		if err != nil {
			return DefaultOwnerMigrationResult{}, err
		}
		snapshot.ProfileState, err = loadDefaultOwnerProfileState(ctx, s.db)
		if err != nil {
			return DefaultOwnerMigrationResult{}, err
		}
		result.Phase = "DRY_RUN"
		result.ProgressRows = int64(len(snapshot.Progress))
		result.EventRows = int64(len(snapshot.Events))
		result.SourceDigest = digestDefaultOwnerSnapshot(snapshot)
		result.ProfileStateRows, result.ProfileStateTotal = countDefaultOwnerProfileState(snapshot.ProfileState)
		result.ClaimStatus, err = inspectDefaultOwnerClaim(ctx, s.db, options.OwnerSubject)
		if err != nil {
			return DefaultOwnerMigrationResult{}, err
		}
		return result, nil
	case defaultOwnerActionApply:
		if err := s.backupDefaultOwner(ctx, options); err != nil {
			return DefaultOwnerMigrationResult{}, err
		}
		return s.resumeDefaultOwner(ctx, options, result)
	case defaultOwnerActionResume:
		return s.resumeDefaultOwner(ctx, options, result)
	case defaultOwnerActionRollback:
		return s.rollbackDefaultOwner(ctx, options, result)
	default:
		// validateDefaultOwnerMigrationOptions rejects this before any database
		// access. Keep this branch fail-closed if the action set changes later.
		return DefaultOwnerMigrationResult{}, errors.New("unsupported default-owner migration action")
	}
}

// validateDefaultOwnerMigrationOptions is intentionally database-free. main
// invokes it before OpenStore, which may apply schema migrations and perform
// startup maintenance writes. RunDefaultOwnerMigration invokes it again so
// callers outside main cannot bypass the guardrails.
func validateDefaultOwnerMigrationOptions(options DefaultOwnerMigrationOptions) (DefaultOwnerMigrationOptions, error) {
	options.Action = strings.ToLower(strings.TrimSpace(options.Action))
	if options.Action == "" {
		options.Action = defaultOwnerActionDryRun
	}
	options.MigrationID = strings.TrimSpace(options.MigrationID)
	options.OwnerSubject = strings.TrimSpace(options.OwnerSubject)
	switch options.Action {
	case defaultOwnerActionDryRun, defaultOwnerActionApply, defaultOwnerActionResume, defaultOwnerActionRollback:
	default:
		return DefaultOwnerMigrationOptions{}, fmt.Errorf("unsupported default-owner migration action %q", options.Action)
	}
	if err := validateCatalogSubject(options.OwnerSubject); err != nil {
		return DefaultOwnerMigrationOptions{}, errors.New("an explicit valid default-owner subject is required")
	}
	if options.Action != defaultOwnerActionDryRun && !defaultOwnerMigrationIDPattern.MatchString(options.MigrationID) {
		return DefaultOwnerMigrationOptions{}, errors.New("apply, resume, and rollback require a safe explicit migration ID")
	}
	if options.Action == defaultOwnerActionDryRun && options.MigrationID != "" && !defaultOwnerMigrationIDPattern.MatchString(options.MigrationID) {
		return DefaultOwnerMigrationOptions{}, errors.New("migration ID is invalid")
	}
	if options.Action != defaultOwnerActionDryRun && options.LegacyCompatibilityEnabled {
		return DefaultOwnerMigrationOptions{}, errors.New("disable legacy_personalization before apply, resume, or rollback")
	}
	if !options.ServiceStoppedConfirmed {
		return DefaultOwnerMigrationOptions{}, errors.New("every default-owner migration action, including dry-run, requires explicit confirmation that all catalog personalization writers are stopped")
	}
	return options, nil
}

func (s *Store) backupDefaultOwner(ctx context.Context, options DefaultOwnerMigrationOptions) error {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelSerializable})
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err = loadDefaultOwnerJournal(ctx, tx, options.MigrationID); err == nil {
		return errors.New("migration ID already exists; use resume")
	} else if !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	var active int
	if err = tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM default_owner_migrations WHERE phase<>?`, defaultOwnerPhaseRolledBack).Scan(&active); err != nil {
		return err
	}
	if active != 0 {
		return errors.New("another default-owner migration is active or complete")
	}
	if status, err := inspectDefaultOwnerClaim(ctx, tx, options.OwnerSubject); err != nil {
		return err
	} else if status != "available" {
		return fmt.Errorf("default profile claim is not available: %s", status)
	}

	now := time.Now().UTC().Truncate(time.Millisecond).UnixMilli()
	if _, err = tx.ExecContext(ctx, `
		INSERT INTO default_owner_migrations(
			migration_id,owner_subject,phase,source_progress_count,source_event_count,
			source_digest,started_at,updated_at
		) VALUES(?,?,?,?,?,?,?,?)
	`, options.MigrationID, options.OwnerSubject, defaultOwnerPhaseBackedUp, 0, 0, "", now, now); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, `
		INSERT INTO default_owner_progress_backup(
			migration_id,media_id,media_type,parent_series_id,position_ms,duration_ms,
			completed,removed,played_at,event_id,updated_at,revision
		)
		SELECT ?,media_id,media_type,parent_series_id,position_ms,duration_ms,
			completed,removed,played_at,event_id,updated_at,revision
		FROM playback_progress
	`, options.MigrationID); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, `
		INSERT INTO default_owner_event_backup(
			migration_id,event_id,media_id,operation,position_ms,duration_ms,completed,
			played_at,client_played_at,received_at
		)
		SELECT ?,event_id,media_id,operation,position_ms,duration_ms,completed,
			played_at,client_played_at,received_at
		FROM playback_events
	`, options.MigrationID); err != nil {
		return err
	}
	snapshot, err := loadDefaultOwnerBackupSnapshot(ctx, tx, options.MigrationID)
	if err != nil {
		return err
	}
	snapshot.ProfileState, err = loadDefaultOwnerProfileState(ctx, tx)
	if err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, `
		UPDATE default_owner_migrations
		SET source_progress_count=?,source_event_count=?,source_digest=?,updated_at=?
		WHERE migration_id=? AND phase=?
	`, len(snapshot.Progress), len(snapshot.Events), digestDefaultOwnerSnapshot(snapshot), now, options.MigrationID, defaultOwnerPhaseBackedUp); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) resumeDefaultOwner(ctx context.Context, options DefaultOwnerMigrationOptions, result DefaultOwnerMigrationResult) (DefaultOwnerMigrationResult, error) {
	for {
		journal, err := loadDefaultOwnerJournal(ctx, s.db, options.MigrationID)
		if err != nil {
			if errors.Is(err, sql.ErrNoRows) {
				return DefaultOwnerMigrationResult{}, errors.New("migration checkpoint was not found")
			}
			return DefaultOwnerMigrationResult{}, err
		}
		if journal.OwnerSubject != options.OwnerSubject {
			return DefaultOwnerMigrationResult{}, errors.New("migration checkpoint belongs to a different owner subject")
		}
		switch journal.Phase {
		case defaultOwnerPhaseBackedUp:
			err = s.claimDefaultOwnerProfile(ctx, journal)
		case defaultOwnerPhaseProfileClaimed:
			err = s.copyDefaultOwnerProgress(ctx, journal)
		case defaultOwnerPhaseProgressCopied:
			err = s.copyDefaultOwnerEvents(ctx, journal)
		case defaultOwnerPhaseEventsCopied:
			err = s.completeDefaultOwner(ctx, journal)
		case defaultOwnerPhaseComplete:
			if err = verifyDefaultOwnerProfileState(ctx, s.db, journal); err != nil {
				return DefaultOwnerMigrationResult{}, fmt.Errorf("completed default-owner profile state diverged: %w", err)
			}
			if err = verifyDefaultOwnerProgress(ctx, s.db, journal); err != nil {
				return DefaultOwnerMigrationResult{}, fmt.Errorf("completed default-owner progress diverged: %w", err)
			}
			if err = verifyDefaultOwnerEvents(ctx, s.db, journal); err != nil {
				return DefaultOwnerMigrationResult{}, fmt.Errorf("completed default-owner events diverged: %w", err)
			}
			return s.attachDefaultOwnerProfileCounts(ctx, fillDefaultOwnerResult(result, journal))
		case defaultOwnerPhaseRolledBack:
			return DefaultOwnerMigrationResult{}, errors.New("migration was rolled back and cannot be resumed")
		default:
			return DefaultOwnerMigrationResult{}, errors.New("migration checkpoint has an unknown phase")
		}
		if err != nil {
			return DefaultOwnerMigrationResult{}, fmt.Errorf("default-owner phase %s: %w", journal.Phase, err)
		}
	}
}

func (s *Store) claimDefaultOwnerProfile(ctx context.Context, journal defaultOwnerJournal) error {
	return s.withDefaultOwnerPhase(ctx, journal, defaultOwnerPhaseBackedUp, defaultOwnerPhaseProfileClaimed, func(tx *sql.Tx) error {
		if err := verifyDefaultOwnerProfileState(ctx, tx, journal); err != nil {
			return err
		}
		status, err := inspectDefaultOwnerClaim(ctx, tx, journal.OwnerSubject)
		if err != nil {
			return err
		}
		if status != "available" {
			return fmt.Errorf("default profile claim is not available: %s", status)
		}
		now := time.Now().UTC().Truncate(time.Millisecond).UnixMilli()
		_, err = tx.ExecContext(ctx, `
			INSERT INTO account_profiles(subject_id,profile_id,storage_profile_id,created_at,updated_at)
			VALUES(?,?,?,?,?)
		`, journal.OwnerSubject, defaultProfileID, defaultProfileID, now, now)
		return err
	})
}

func (s *Store) copyDefaultOwnerProgress(ctx context.Context, journal defaultOwnerJournal) error {
	return s.withDefaultOwnerPhase(ctx, journal, defaultOwnerPhaseProfileClaimed, defaultOwnerPhaseProgressCopied, func(tx *sql.Tx) error {
		if err := verifyDefaultOwnerProfileState(ctx, tx, journal); err != nil {
			return err
		}
		if err := requireEmptyAccountPlayback(ctx, tx, journal.OwnerSubject, true, true); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO account_playback_progress(
				subject_id,profile_id,media_id,media_type,parent_series_id,position_ms,
				duration_ms,completed,removed,played_at,event_id,updated_at,revision
			)
			SELECT ?,?,media_id,media_type,parent_series_id,position_ms,duration_ms,
				completed,removed,played_at,event_id,updated_at,revision
			FROM default_owner_progress_backup WHERE migration_id=?
		`, journal.OwnerSubject, defaultProfileID, journal.MigrationID); err != nil {
			return err
		}
		return verifyDefaultOwnerProgress(ctx, tx, journal)
	})
}

func (s *Store) copyDefaultOwnerEvents(ctx context.Context, journal defaultOwnerJournal) error {
	return s.withDefaultOwnerPhase(ctx, journal, defaultOwnerPhaseProgressCopied, defaultOwnerPhaseEventsCopied, func(tx *sql.Tx) error {
		if err := verifyDefaultOwnerProfileState(ctx, tx, journal); err != nil {
			return err
		}
		if err := requireEmptyAccountPlayback(ctx, tx, journal.OwnerSubject, false, true); err != nil {
			return err
		}
		if err := verifyDefaultOwnerProgress(ctx, tx, journal); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO account_playback_events(
				subject_id,profile_id,event_id,media_id,operation,position_ms,duration_ms,
				completed,played_at,client_played_at,received_at
			)
			SELECT ?,?,event_id,media_id,operation,position_ms,duration_ms,completed,
				played_at,client_played_at,received_at
			FROM default_owner_event_backup WHERE migration_id=?
		`, journal.OwnerSubject, defaultProfileID, journal.MigrationID); err != nil {
			return err
		}
		if err := copyDefaultOwnerWorkHistory(ctx, tx, journal); err != nil {
			return err
		}
		return verifyDefaultOwnerEvents(ctx, tx, journal)
	})
}

func (s *Store) completeDefaultOwner(ctx context.Context, journal defaultOwnerJournal) error {
	return s.withDefaultOwnerPhase(ctx, journal, defaultOwnerPhaseEventsCopied, defaultOwnerPhaseComplete, func(tx *sql.Tx) error {
		if err := verifyDefaultOwnerProfileState(ctx, tx, journal); err != nil {
			return err
		}
		if err := verifyDefaultOwnerProgress(ctx, tx, journal); err != nil {
			return err
		}
		return verifyDefaultOwnerEvents(ctx, tx, journal)
	})
}

func (s *Store) withDefaultOwnerPhase(ctx context.Context, journal defaultOwnerJournal, from, to string, operation func(*sql.Tx) error) error {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelSerializable})
	if err != nil {
		return err
	}
	defer tx.Rollback()
	current, err := loadDefaultOwnerJournal(ctx, tx, journal.MigrationID)
	if err != nil {
		return err
	}
	if current.OwnerSubject != journal.OwnerSubject || current.Phase != from {
		return errors.New("migration checkpoint changed concurrently")
	}
	if err = operation(tx); err != nil {
		return err
	}
	now := time.Now().UTC().Truncate(time.Millisecond).UnixMilli()
	result, err := tx.ExecContext(ctx, `
		UPDATE default_owner_migrations
		SET phase=?,updated_at=?,completed_at=CASE WHEN ?=? THEN ? ELSE completed_at END
		WHERE migration_id=? AND owner_subject=? AND phase=?
	`, to, now, to, defaultOwnerPhaseComplete, now, journal.MigrationID, journal.OwnerSubject, from)
	if err != nil {
		return err
	}
	if rows, _ := result.RowsAffected(); rows != 1 {
		return errors.New("migration checkpoint update lost its compare-and-set")
	}
	return tx.Commit()
}

func (s *Store) rollbackDefaultOwner(ctx context.Context, options DefaultOwnerMigrationOptions, result DefaultOwnerMigrationResult) (DefaultOwnerMigrationResult, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelSerializable})
	if err != nil {
		return DefaultOwnerMigrationResult{}, err
	}
	defer tx.Rollback()
	journal, err := loadDefaultOwnerJournal(ctx, tx, options.MigrationID)
	if err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return DefaultOwnerMigrationResult{}, errors.New("migration checkpoint was not found")
		}
		return DefaultOwnerMigrationResult{}, err
	}
	if journal.OwnerSubject != options.OwnerSubject {
		return DefaultOwnerMigrationResult{}, errors.New("migration checkpoint belongs to a different owner subject")
	}
	if journal.Phase == defaultOwnerPhaseRolledBack {
		return s.attachDefaultOwnerProfileCounts(ctx, fillDefaultOwnerResult(result, journal))
	}
	phaseRank := defaultOwnerPhaseRank(journal.Phase)
	if phaseRank < 1 {
		return DefaultOwnerMigrationResult{}, errors.New("migration checkpoint has an unknown phase")
	}
	if phaseRank >= defaultOwnerPhaseRank(defaultOwnerPhaseProgressCopied) {
		if err = verifyDefaultOwnerProgress(ctx, tx, journal); err != nil {
			return DefaultOwnerMigrationResult{}, fmt.Errorf("rollback refused because account progress diverged: %w", err)
		}
	} else if err = requireEmptyAccountPlayback(ctx, tx, journal.OwnerSubject, true, false); err != nil {
		return DefaultOwnerMigrationResult{}, fmt.Errorf("rollback refused: %w", err)
	}
	if phaseRank >= defaultOwnerPhaseRank(defaultOwnerPhaseEventsCopied) {
		if err = verifyDefaultOwnerEvents(ctx, tx, journal); err != nil {
			return DefaultOwnerMigrationResult{}, fmt.Errorf("rollback refused because account events diverged: %w", err)
		}
	} else if err = requireEmptyAccountPlayback(ctx, tx, journal.OwnerSubject, false, true); err != nil {
		return DefaultOwnerMigrationResult{}, fmt.Errorf("rollback refused: %w", err)
	}
	if phaseRank >= defaultOwnerPhaseRank(defaultOwnerPhaseProfileClaimed) {
		if err = verifyDefaultOwnerProfileState(ctx, tx, journal); err != nil {
			return DefaultOwnerMigrationResult{}, fmt.Errorf("rollback refused because transferred profile state diverged: %w", err)
		}
		var storageProfile string
		if err = tx.QueryRowContext(ctx, `
			SELECT storage_profile_id FROM account_profiles WHERE subject_id=? AND profile_id=?
		`, journal.OwnerSubject, defaultProfileID).Scan(&storageProfile); err != nil || storageProfile != defaultProfileID {
			return DefaultOwnerMigrationResult{}, errors.New("rollback refused because the profile claim is missing or changed")
		}
	}
	var subtitlePreferenceRows int
	if err = tx.QueryRowContext(ctx, `
		SELECT
			(SELECT COUNT(*) FROM account_subtitle_preferences WHERE subject_id=? AND profile_id=?) +
			(SELECT COUNT(*) FROM account_subtitle_preference_events WHERE subject_id=? AND profile_id=?)
	`, journal.OwnerSubject, defaultProfileID, journal.OwnerSubject, defaultProfileID).Scan(&subtitlePreferenceRows); err != nil {
		return DefaultOwnerMigrationResult{}, err
	}
	if subtitlePreferenceRows != 0 {
		return DefaultOwnerMigrationResult{}, errors.New("rollback refused because account subtitle preferences diverged")
	}
	if _, err = tx.ExecContext(ctx, `DELETE FROM account_playback_events WHERE subject_id=? AND profile_id=?`, journal.OwnerSubject, defaultProfileID); err != nil {
		return DefaultOwnerMigrationResult{}, err
	}
	if _, err = tx.ExecContext(ctx, `DELETE FROM account_playback_progress WHERE subject_id=? AND profile_id=?`, journal.OwnerSubject, defaultProfileID); err != nil {
		return DefaultOwnerMigrationResult{}, err
	}
	if err = bumpContentIdentityEpoch(ctx, tx); err != nil {
		return DefaultOwnerMigrationResult{}, err
	}
	if phaseRank >= defaultOwnerPhaseRank(defaultOwnerPhaseProfileClaimed) {
		if _, err = tx.ExecContext(ctx, `DELETE FROM account_profiles WHERE subject_id=? AND profile_id=? AND storage_profile_id=?`, journal.OwnerSubject, defaultProfileID, defaultProfileID); err != nil {
			return DefaultOwnerMigrationResult{}, err
		}
	}
	now := time.Now().UTC().Truncate(time.Millisecond).UnixMilli()
	if _, err = tx.ExecContext(ctx, `
		UPDATE default_owner_migrations SET phase=?,updated_at=?,rolled_back_at=?
		WHERE migration_id=? AND owner_subject=? AND phase=?
	`, defaultOwnerPhaseRolledBack, now, now, journal.MigrationID, journal.OwnerSubject, journal.Phase); err != nil {
		return DefaultOwnerMigrationResult{}, err
	}
	if err = tx.Commit(); err != nil {
		return DefaultOwnerMigrationResult{}, err
	}
	journal.Phase = defaultOwnerPhaseRolledBack
	return s.attachDefaultOwnerProfileCounts(ctx, fillDefaultOwnerResult(result, journal))
}

func inspectDefaultOwnerClaim(ctx context.Context, queryer migrationQueryer, ownerSubject string) (string, error) {
	var subject string
	err := queryer.QueryRowContext(ctx, `SELECT subject_id FROM account_profiles WHERE storage_profile_id=?`, defaultProfileID).Scan(&subject)
	if err == nil {
		if subject == ownerSubject {
			return "already_claimed_by_target", nil
		}
		return "claimed_by_another_subject", nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return "", err
	}
	var storage string
	err = queryer.QueryRowContext(ctx, `SELECT storage_profile_id FROM account_profiles WHERE subject_id=? AND profile_id=?`, ownerSubject, defaultProfileID).Scan(&storage)
	if err == nil {
		return "target_already_has_another_profile", nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return "", err
	}
	return "available", nil
}

func loadDefaultOwnerJournal(ctx context.Context, queryer migrationQueryer, migrationID string) (defaultOwnerJournal, error) {
	var journal defaultOwnerJournal
	err := queryer.QueryRowContext(ctx, `
		SELECT migration_id,owner_subject,phase,source_progress_count,source_event_count,
			source_digest,started_at
		FROM default_owner_migrations WHERE migration_id=?
	`, migrationID).Scan(
		&journal.MigrationID, &journal.OwnerSubject, &journal.Phase, &journal.ProgressRows,
		&journal.EventRows, &journal.SourceDigest, &journal.StartedAt,
	)
	return journal, err
}

func loadLegacyDefaultOwnerSnapshot(ctx context.Context, queryer migrationQueryer) (defaultOwnerSnapshot, error) {
	return loadDefaultOwnerSnapshot(ctx, queryer, `
		SELECT media_id,media_type,parent_series_id,position_ms,duration_ms,completed,
			removed,played_at,event_id,updated_at,revision
		FROM playback_progress ORDER BY media_id
	`, nil, `
		SELECT event_id,media_id,operation,position_ms,duration_ms,completed,played_at,
			client_played_at,received_at
		FROM playback_events ORDER BY event_id
	`, nil)
}

func loadDefaultOwnerBackupSnapshot(ctx context.Context, queryer migrationQueryer, migrationID string) (defaultOwnerSnapshot, error) {
	return loadDefaultOwnerSnapshot(ctx, queryer, `
		SELECT media_id,media_type,parent_series_id,position_ms,duration_ms,completed,
			removed,played_at,event_id,updated_at,revision
		FROM default_owner_progress_backup WHERE migration_id=? ORDER BY media_id
	`, []any{migrationID}, `
		SELECT event_id,media_id,operation,position_ms,duration_ms,completed,played_at,
			client_played_at,received_at
		FROM default_owner_event_backup WHERE migration_id=? ORDER BY event_id
	`, []any{migrationID})
}

func loadDefaultOwnerAccountSnapshot(ctx context.Context, queryer migrationQueryer, ownerSubject string) (defaultOwnerSnapshot, error) {
	return loadDefaultOwnerSnapshot(ctx, queryer, `
		SELECT media_id,media_type,parent_series_id,position_ms,duration_ms,completed,
			removed,played_at,event_id,updated_at,revision
		FROM account_playback_progress WHERE subject_id=? AND profile_id=? ORDER BY media_id
	`, []any{ownerSubject, defaultProfileID}, `
		SELECT event_id,media_id,operation,position_ms,duration_ms,completed,played_at,
			client_played_at,received_at
		FROM account_playback_events WHERE subject_id=? AND profile_id=? ORDER BY event_id
	`, []any{ownerSubject, defaultProfileID})
}

func loadDefaultOwnerProfileState(ctx context.Context, queryer migrationQueryer) ([]defaultOwnerProfileStateTable, error) {
	queries := []struct {
		name  string
		query string
	}{
		{name: "profiles", query: `
			SELECT id,name,created_at,updated_at
			FROM profiles WHERE id=? ORDER BY id
		`},
		{name: "interaction_events", query: `
			SELECT event_id,installation_id,session_id,canonical_work_id,offer_id,
				media_id,subject_type,subject_id,item_id,delivery_id,snapshot_id,
				model_version,section_id,row_index,rank,event_type,event_at,
				client_event_at,received_at,payload_hash,position_ms,duration_ms,
				engaged_ms,failure_category,failure_code,failure_http_status,
				undo_event_id
			FROM interaction_events WHERE profile_id=? ORDER BY event_id
		`},
		{name: "recommendation_exposures", query: `
			SELECT session_id,delivery_id,item_id,event_id,exposed_at
			FROM recommendation_exposures WHERE profile_id=?
			ORDER BY session_id,delivery_id,item_id
		`},
		{name: "recommendation_feedback", query: `
			SELECT subject_type,subject_id,feedback_type,active,canonical_work_id,
				offer_id,media_id,event_at,source_event_id,updated_at,revision
			FROM recommendation_feedback WHERE profile_id=?
			ORDER BY subject_type,subject_id,feedback_type
		`},
		{name: "interaction_effects", query: `
			SELECT event_id,taste_changed,health_status,health_changed,dirty_applied_at,
				created_at,updated_at
			FROM interaction_effects WHERE profile_id=? ORDER BY event_id
		`},
		{name: "recommendation_snapshots", query: `
			SELECT snapshot_id,status,revision,model_version,build_key_hash,generated_at,
				expires_at,completed_at,failed_at,failure_category,created_at
			FROM recommendation_snapshots WHERE profile_id=? ORDER BY snapshot_id
		`},
		{name: "recommendation_snapshot_rows", query: `
			SELECT snapshot_row.snapshot_id,snapshot_row.row_index,snapshot_row.row_id,
				snapshot_row.row_kind,snapshot_row.title
			FROM recommendation_snapshot_rows snapshot_row
			JOIN recommendation_snapshots snapshot ON snapshot.snapshot_id=snapshot_row.snapshot_id
			WHERE snapshot.profile_id=? ORDER BY snapshot_row.snapshot_id,snapshot_row.row_index
		`},
		{name: "recommendation_snapshot_items", query: `
			SELECT snapshot_item.snapshot_id,snapshot_item.row_index,snapshot_item.rank,
				snapshot_item.item_id,snapshot_item.delivery_id,snapshot_item.work_id,
				snapshot_item.offer_id,snapshot_item.media_id,snapshot_item.provider_id,
				snapshot_item.score,snapshot_item.reason_code,
				snapshot_item.reason_params_json,snapshot_item.allowed_actions_json
			FROM recommendation_snapshot_items snapshot_item
			JOIN recommendation_snapshots snapshot ON snapshot.snapshot_id=snapshot_item.snapshot_id
			WHERE snapshot.profile_id=?
			ORDER BY snapshot_item.snapshot_id,snapshot_item.row_index,snapshot_item.rank
		`},
		{name: "recommendation_active_snapshots", query: `
			SELECT snapshot_id,updated_at
			FROM recommendation_active_snapshots WHERE profile_id=? ORDER BY snapshot_id
		`},
		{name: "recommendation_profile_pipeline_state", query: `
			SELECT dirty_revision,dirty_at,requested_state_hash,requested_dirty_revision,
				requested_refresh_epoch,current_build_job_id,published_dirty_revision,
				published_refresh_epoch,published_snapshot_id,updated_at
			FROM recommendation_profile_pipeline_state WHERE profile_id=?
		`},
		{name: "recommendation_profile_dirty_events", query: `
			SELECT idempotency_key,changed_at
			FROM recommendation_profile_dirty_events WHERE profile_id=?
			ORDER BY idempotency_key
		`},
	}
	state := make([]defaultOwnerProfileStateTable, 0, len(queries))
	for _, candidate := range queries {
		rows, err := queryer.QueryContext(ctx, candidate.query, defaultProfileID)
		if err != nil {
			return nil, fmt.Errorf("read default profile %s checkpoint: %w", candidate.name, err)
		}
		columns, err := rows.Columns()
		if err != nil {
			rows.Close()
			return nil, err
		}
		table := defaultOwnerProfileStateTable{Name: candidate.name, Rows: make([][]any, 0)}
		for rows.Next() {
			values := make([]any, len(columns))
			destinations := make([]any, len(columns))
			for index := range values {
				destinations[index] = &values[index]
			}
			if err = rows.Scan(destinations...); err != nil {
				rows.Close()
				return nil, err
			}
			for index, value := range values {
				if bytes, ok := value.([]byte); ok {
					values[index] = string(bytes)
				}
			}
			table.Rows = append(table.Rows, values)
		}
		if err = rows.Err(); err != nil {
			rows.Close()
			return nil, err
		}
		rows.Close()
		state = append(state, table)
	}
	return state, nil
}

func loadDefaultOwnerSnapshot(ctx context.Context, queryer migrationQueryer, progressQuery string, progressArgs []any, eventQuery string, eventArgs []any) (defaultOwnerSnapshot, error) {
	var snapshot defaultOwnerSnapshot
	rows, err := queryer.QueryContext(ctx, progressQuery, progressArgs...)
	if err != nil {
		return snapshot, err
	}
	for rows.Next() {
		var row defaultOwnerProgressRow
		if err = rows.Scan(&row.MediaID, &row.MediaType, &row.ParentSeriesID, &row.PositionMS,
			&row.DurationMS, &row.Completed, &row.Removed, &row.PlayedAt, &row.EventID,
			&row.UpdatedAt, &row.Revision); err != nil {
			rows.Close()
			return snapshot, err
		}
		snapshot.Progress = append(snapshot.Progress, row)
	}
	if err = rows.Err(); err != nil {
		rows.Close()
		return snapshot, err
	}
	rows.Close()

	rows, err = queryer.QueryContext(ctx, eventQuery, eventArgs...)
	if err != nil {
		return snapshot, err
	}
	defer rows.Close()
	for rows.Next() {
		var row defaultOwnerEventRow
		if err = rows.Scan(&row.EventID, &row.MediaID, &row.Operation, &row.PositionMS,
			&row.DurationMS, &row.Completed, &row.PlayedAt, &row.ClientPlayedAt,
			&row.ReceivedAt); err != nil {
			return snapshot, err
		}
		snapshot.Events = append(snapshot.Events, row)
	}
	return snapshot, rows.Err()
}

func digestDefaultOwnerSnapshot(snapshot defaultOwnerSnapshot) string {
	digest := sha256.New()
	_, _ = digest.Write([]byte("openiptv-default-owner-v1\n"))
	encodeSnapshotRows(digest, "progress", snapshot.Progress)
	encodeSnapshotRows(digest, "events", snapshot.Events)
	encodeSnapshotRows(digest, "profile_state", snapshot.ProfileState)
	return hex.EncodeToString(digest.Sum(nil))
}

func countDefaultOwnerProfileState(state []defaultOwnerProfileStateTable) (map[string]int64, int64) {
	counts := make(map[string]int64, len(state))
	var total int64
	for _, table := range state {
		count := int64(len(table.Rows))
		counts[table.Name] = count
		total += count
	}
	return counts, total
}

func (s *Store) attachDefaultOwnerProfileCounts(ctx context.Context, result DefaultOwnerMigrationResult) (DefaultOwnerMigrationResult, error) {
	state, err := loadDefaultOwnerProfileState(ctx, s.db)
	if err != nil {
		return DefaultOwnerMigrationResult{}, err
	}
	result.ProfileStateRows, result.ProfileStateTotal = countDefaultOwnerProfileState(state)
	return result, nil
}

func encodeSnapshotRows(digest hash.Hash, kind string, rows any) {
	encoder := json.NewEncoder(digest)
	_ = encoder.Encode(struct {
		Kind string `json:"kind"`
		Rows any    `json:"rows"`
	}{Kind: kind, Rows: rows})
}

func verifyDefaultOwnerProgress(ctx context.Context, queryer migrationQueryer, journal defaultOwnerJournal) error {
	backup, err := loadDefaultOwnerBackupSnapshot(ctx, queryer, journal.MigrationID)
	if err != nil {
		return err
	}
	account, err := loadDefaultOwnerAccountSnapshot(ctx, queryer, journal.OwnerSubject)
	if err != nil {
		return err
	}
	if !reflect.DeepEqual(backup.Progress, account.Progress) || int64(len(account.Progress)) != journal.ProgressRows {
		return errors.New("account progress does not exactly match the checkpoint backup")
	}
	return nil
}

func verifyDefaultOwnerEvents(ctx context.Context, queryer migrationQueryer, journal defaultOwnerJournal) error {
	backup, err := loadDefaultOwnerBackupSnapshot(ctx, queryer, journal.MigrationID)
	if err != nil {
		return err
	}
	account, err := loadDefaultOwnerAccountSnapshot(ctx, queryer, journal.OwnerSubject)
	if err != nil {
		return err
	}
	if !reflect.DeepEqual(backup.Events, account.Events) || int64(len(account.Events)) != journal.EventRows {
		return errors.New("account events do not exactly match the checkpoint backup")
	}
	return nil
}

func verifyDefaultOwnerProfileState(ctx context.Context, queryer migrationQueryer, journal defaultOwnerJournal) error {
	snapshot, err := loadDefaultOwnerBackupSnapshot(ctx, queryer, journal.MigrationID)
	if err != nil {
		return err
	}
	snapshot.ProfileState, err = loadDefaultOwnerProfileState(ctx, queryer)
	if err != nil {
		return err
	}
	if digestDefaultOwnerSnapshot(snapshot) != journal.SourceDigest {
		return errors.New("default profile interactions, feedback, recommendation snapshots, or pipeline state changed after backup")
	}
	return nil
}

func requireEmptyAccountPlayback(ctx context.Context, queryer migrationQueryer, ownerSubject string, progress, events bool) error {
	if progress {
		var count int64
		if err := queryer.QueryRowContext(ctx, `SELECT COUNT(*) FROM account_playback_progress WHERE subject_id=? AND profile_id=?`, ownerSubject, defaultProfileID).Scan(&count); err != nil {
			return err
		}
		if count != 0 {
			return errors.New("account progress already exists for the target scope")
		}
	}
	if events {
		var count int64
		if err := queryer.QueryRowContext(ctx, `SELECT COUNT(*) FROM account_playback_events WHERE subject_id=? AND profile_id=?`, ownerSubject, defaultProfileID).Scan(&count); err != nil {
			return err
		}
		if count != 0 {
			return errors.New("account playback events already exist for the target scope")
		}
	}
	return nil
}

func defaultOwnerPhaseRank(phase string) int {
	switch phase {
	case defaultOwnerPhaseBackedUp:
		return 1
	case defaultOwnerPhaseProfileClaimed:
		return 2
	case defaultOwnerPhaseProgressCopied:
		return 3
	case defaultOwnerPhaseEventsCopied:
		return 4
	case defaultOwnerPhaseComplete:
		return 5
	case defaultOwnerPhaseRolledBack:
		return 6
	default:
		return 0
	}
}

func fillDefaultOwnerResult(result DefaultOwnerMigrationResult, journal defaultOwnerJournal) DefaultOwnerMigrationResult {
	result.MigrationID = journal.MigrationID
	result.Phase = journal.Phase
	result.ProgressRows = journal.ProgressRows
	result.EventRows = journal.EventRows
	result.SourceDigest = journal.SourceDigest
	result.ClaimStatus = "claimed_by_target"
	if journal.Phase == defaultOwnerPhaseRolledBack {
		result.ClaimStatus = "released"
	}
	return result
}
