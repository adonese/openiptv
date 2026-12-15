package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net/url"
	"strings"
	"time"
)

const (
	progressTombstoneRecoveryActionDryRun  = "dry-run"
	progressTombstoneRecoveryActionApply   = "apply"
	progressTombstoneRecoveryExpectedRows  = 2
	progressTombstoneRecoverySchemaVersion = 4
	progressTombstoneRecoveryDigestPrefix  = "openiptv-progress-tombstone-recovery-v1"
	progressTombstoneRecoveryEventPrefix   = "progress-recovery-v1:"
)

type ProgressTombstoneRecoveryOptions struct {
	Action                     string
	MigrationID                string
	OwnerSubject               string
	ExpectedCount              int
	ExpectedDigest             string
	LegacyCompatibilityEnabled bool
	ServiceStoppedConfirmed    bool
	BackupVerified             bool
}

// OpenProgressTombstoneRecoveryStore deliberately bypasses Store.init. The
// recovery command must run only after the normal candidate service has
// installed schema version 4, and must not perform unrelated migrations,
// maintenance, or archive-outbox work at the stopped recovery boundary.
func OpenProgressTombstoneRecoveryStore(databaseURL string, readOnly bool) (*Store, error) {
	registerPostgresDriver()
	recoveryURL, err := progressTombstoneRecoveryDatabaseURL(databaseURL, readOnly)
	if err != nil {
		return nil, err
	}
	applicationName := "openiptv-progress-recovery-apply"
	if readOnly {
		applicationName = "openiptv-progress-recovery-dry-run"
	}
	db, err := openPostgresDatabase(recoveryURL, applicationName, 2, 1)
	if err != nil {
		return nil, fmt.Errorf("open PostgreSQL recovery database: %w", err)
	}
	store := &Store{db: db}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err = verifyProgressTombstoneRecoverySchema(ctx, db, readOnly); err != nil {
		_ = db.Close()
		return nil, err
	}
	return store, nil
}

func progressTombstoneRecoveryDatabaseURL(databaseURL string, readOnly bool) (string, error) {
	parsed, err := url.Parse(strings.TrimSpace(databaseURL))
	if err != nil || (parsed.Scheme != "postgres" && parsed.Scheme != "postgresql") {
		return "", errors.New("progress tombstone recovery requires a PostgreSQL database URL")
	}
	parameters := parsed.Query()
	if readOnly {
		parameters.Set("default_transaction_read_only", "on")
	} else {
		parameters.Set("default_transaction_read_only", "off")
	}
	parsed.RawQuery = parameters.Encode()
	return parsed.String(), nil
}

func verifyProgressTombstoneRecoverySchema(ctx context.Context, db *sql.DB, readOnly bool) error {
	var version int
	var dirty bool
	if err := db.QueryRowContext(ctx, `SELECT version,dirty FROM schema_migrations`).Scan(&version, &dirty); err != nil {
		return fmt.Errorf("verify recovery schema ledger: %w", err)
	}
	if version != progressTombstoneRecoverySchemaVersion || dirty {
		return fmt.Errorf("progress tombstone recovery requires clean main schema version %d", progressTombstoneRecoverySchemaVersion)
	}
	var relationCount int
	if err := db.QueryRowContext(ctx, `
		SELECT COUNT(*) FROM (
			VALUES
				(to_regclass('public.account_profiles')),
				(to_regclass('public.account_playback_progress')),
				(to_regclass('public.account_playback_events')),
				(to_regclass('public.default_owner_migrations')),
				(to_regclass('public.default_owner_progress_backup')),
				(to_regclass('public.default_owner_event_backup'))
		) AS required(relation_name)
		WHERE relation_name IS NOT NULL
	`).Scan(&relationCount); err != nil {
		return fmt.Errorf("verify recovery relations: %w", err)
	}
	if relationCount != 6 {
		return errors.New("progress tombstone recovery requires all account playback and default-owner relations")
	}
	var setting string
	if err := db.QueryRowContext(ctx, `SHOW default_transaction_read_only`).Scan(&setting); err != nil {
		return fmt.Errorf("verify recovery transaction mode: %w", err)
	}
	wantSetting := "off"
	if readOnly {
		wantSetting = "on"
	}
	if setting != wantSetting {
		return fmt.Errorf("progress tombstone recovery transaction mode is %q, expected %q", setting, wantSetting)
	}
	return nil
}

// ProgressTombstoneRecoveryResult deliberately contains no media or event
// identifiers. Operators approve the digest out of band; the candidate rows
// never leave process memory.
type ProgressTombstoneRecoveryResult struct {
	Action              string   `json:"action"`
	DryRun              bool     `json:"dry_run"`
	MigrationID         string   `json:"migration_id"`
	OwnerSubjectSHA256  string   `json:"owner_subject_sha256"`
	SourceDigest        string   `json:"source_digest"`
	CandidateCount      int      `json:"candidate_count"`
	CandidateDigest     string   `json:"candidate_digest"`
	ExpectedCount       int      `json:"expected_count"`
	ReadyForApply       bool     `json:"ready_for_apply"`
	AppliedCount        int      `json:"applied_count"`
	RemainingCandidates int      `json:"remaining_candidates"`
	Warnings            []string `json:"warnings"`
}

type progressTombstoneRecoveryCandidate struct {
	MediaID             string `json:"media_id"`
	MediaType           string `json:"media_type"`
	ParentSeriesID      string `json:"parent_series_id"`
	PositionMS          int64  `json:"position_ms"`
	DurationMS          int64  `json:"duration_ms"`
	Completed           int64  `json:"completed"`
	BackupPlayedAt      int64  `json:"backup_played_at"`
	BackupEventID       string `json:"backup_event_id"`
	BackupUpdatedAt     int64  `json:"backup_updated_at"`
	BackupRevision      int64  `json:"backup_revision"`
	TombstoneEventID    string `json:"tombstone_event_id"`
	TombstoneUpdatedAt  int64  `json:"tombstone_updated_at"`
	TombstoneRevision   int64  `json:"tombstone_revision"`
	TombstoneReceivedAt int64  `json:"tombstone_received_at"`
}

// validateProgressTombstoneRecoveryOptions is database-free so main can fail
// before OpenStore applies a migration or performs startup maintenance.
func validateProgressTombstoneRecoveryOptions(options ProgressTombstoneRecoveryOptions) (ProgressTombstoneRecoveryOptions, error) {
	options.Action = strings.ToLower(strings.TrimSpace(options.Action))
	if options.Action == "" {
		options.Action = progressTombstoneRecoveryActionDryRun
	}
	options.MigrationID = strings.TrimSpace(options.MigrationID)
	options.OwnerSubject = strings.TrimSpace(options.OwnerSubject)
	options.ExpectedDigest = strings.TrimSpace(options.ExpectedDigest)

	switch options.Action {
	case progressTombstoneRecoveryActionDryRun, progressTombstoneRecoveryActionApply:
	default:
		return ProgressTombstoneRecoveryOptions{}, fmt.Errorf("unsupported progress tombstone recovery action %q", options.Action)
	}
	if !defaultOwnerMigrationIDPattern.MatchString(options.MigrationID) {
		return ProgressTombstoneRecoveryOptions{}, errors.New("a safe explicit completed default-owner migration ID is required")
	}
	if err := validateCatalogSubject(options.OwnerSubject); err != nil {
		return ProgressTombstoneRecoveryOptions{}, errors.New("an explicit valid recovery owner subject is required")
	}
	if options.ExpectedCount != progressTombstoneRecoveryExpectedRows {
		return ProgressTombstoneRecoveryOptions{}, fmt.Errorf("expected candidate count must be explicitly set to exactly %d", progressTombstoneRecoveryExpectedRows)
	}
	if options.ExpectedDigest != "" && !isLowerHexDigest(options.ExpectedDigest) {
		return ProgressTombstoneRecoveryOptions{}, errors.New("expected candidate digest must be a lowercase SHA-256 digest")
	}
	if options.Action == progressTombstoneRecoveryActionApply && options.ExpectedDigest == "" {
		return ProgressTombstoneRecoveryOptions{}, errors.New("apply requires the exact reviewed dry-run candidate digest")
	}
	if options.LegacyCompatibilityEnabled {
		return ProgressTombstoneRecoveryOptions{}, errors.New("disable legacy_personalization before progress tombstone recovery")
	}
	if !options.ServiceStoppedConfirmed {
		return ProgressTombstoneRecoveryOptions{}, errors.New("every progress tombstone recovery action, including dry-run, requires explicit confirmation that all catalog personalization writers are stopped")
	}
	if !options.BackupVerified {
		return ProgressTombstoneRecoveryOptions{}, errors.New("every progress tombstone recovery action requires a matched, verified PostgreSQL backup")
	}
	return options, nil
}

func isLowerHexDigest(value string) bool {
	if len(value) != sha256.Size*2 {
		return false
	}
	decoded, err := hex.DecodeString(value)
	return err == nil && hex.EncodeToString(decoded) == value
}

// RunProgressTombstoneRecovery repairs one specific race during provider adoption.
// It leaves immutable ledger rows intact. Apply appends one deterministic UPSERT per
// candidate and compare-and-swaps the current tombstone in one transaction.
func (s *Store) RunProgressTombstoneRecovery(
	ctx context.Context,
	options ProgressTombstoneRecoveryOptions,
) (ProgressTombstoneRecoveryResult, error) {
	options, err := validateProgressTombstoneRecoveryOptions(options)
	if err != nil {
		return ProgressTombstoneRecoveryResult{}, err
	}

	readOnly := options.Action == progressTombstoneRecoveryActionDryRun
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelSerializable, ReadOnly: readOnly})
	if err != nil {
		return ProgressTombstoneRecoveryResult{}, err
	}
	defer tx.Rollback()

	journal, err := validateProgressTombstoneRecoveryJournal(ctx, tx, options)
	if err != nil {
		return ProgressTombstoneRecoveryResult{}, err
	}
	candidates, err := loadProgressTombstoneRecoveryCandidates(ctx, tx, journal)
	if err != nil {
		return ProgressTombstoneRecoveryResult{}, err
	}

	subjectDigest := sha256.Sum256([]byte(options.OwnerSubject))
	candidateDigest := digestProgressTombstoneRecoveryCandidates(options, journal, candidates)
	result := ProgressTombstoneRecoveryResult{
		Action:              options.Action,
		DryRun:              readOnly,
		MigrationID:         options.MigrationID,
		OwnerSubjectSHA256:  hex.EncodeToString(subjectDigest[:]),
		SourceDigest:        journal.SourceDigest,
		CandidateCount:      len(candidates),
		CandidateDigest:     candidateDigest,
		ExpectedCount:       options.ExpectedCount,
		RemainingCandidates: len(candidates),
		Warnings: []string{
			"keep every catalog personalization writer stopped until verification completes",
			"retain the matched external PostgreSQL backup and the dry-run JSON for rollback and audit",
			"the recovery CLI does not apply schema migrations or open the archive database",
			"candidate identifiers are intentionally represented only by the reviewed digest",
		},
	}
	result.ReadyForApply = len(candidates) == options.ExpectedCount &&
		(options.ExpectedDigest == "" || candidateDigest == options.ExpectedDigest)

	if readOnly {
		if err = tx.Commit(); err != nil {
			return ProgressTombstoneRecoveryResult{}, err
		}
		return result, nil
	}
	if len(candidates) != options.ExpectedCount {
		return ProgressTombstoneRecoveryResult{}, fmt.Errorf("recovery refused: candidate count is %d, expected %d", len(candidates), options.ExpectedCount)
	}
	if candidateDigest != options.ExpectedDigest {
		return ProgressTombstoneRecoveryResult{}, errors.New("recovery refused: current candidate digest does not match the reviewed dry-run digest")
	}

	recoveryAt, err := progressTombstoneRecoveryTimestamp(candidates, time.Now().UTC())
	if err != nil {
		return ProgressTombstoneRecoveryResult{}, err
	}
	for _, candidate := range candidates {
		if err = applyProgressTombstoneRecoveryCandidate(ctx, tx, options, candidate, recoveryAt); err != nil {
			return ProgressTombstoneRecoveryResult{}, err
		}
		result.AppliedCount++
	}

	remaining, err := loadProgressTombstoneRecoveryCandidates(ctx, tx, journal)
	if err != nil {
		return ProgressTombstoneRecoveryResult{}, err
	}
	result.RemainingCandidates = len(remaining)
	if result.RemainingCandidates != 0 {
		return ProgressTombstoneRecoveryResult{}, errors.New("recovery postcondition failed: high-confidence tombstones remain")
	}
	if err = tx.Commit(); err != nil {
		return ProgressTombstoneRecoveryResult{}, err
	}
	return result, nil
}

func validateProgressTombstoneRecoveryJournal(
	ctx context.Context,
	queryer migrationQueryer,
	options ProgressTombstoneRecoveryOptions,
) (defaultOwnerJournal, error) {
	journal, err := loadDefaultOwnerJournal(ctx, queryer, options.MigrationID)
	if errors.Is(err, sql.ErrNoRows) {
		return defaultOwnerJournal{}, errors.New("the specified default-owner migration checkpoint was not found")
	}
	if err != nil {
		return defaultOwnerJournal{}, err
	}
	if journal.OwnerSubject != options.OwnerSubject {
		return defaultOwnerJournal{}, errors.New("the specified default-owner migration belongs to a different owner subject")
	}
	if journal.Phase != defaultOwnerPhaseComplete {
		return defaultOwnerJournal{}, errors.New("the specified default-owner migration is not complete")
	}
	if !isLowerHexDigest(journal.SourceDigest) {
		return defaultOwnerJournal{}, errors.New("the specified default-owner migration has no valid source digest")
	}
	var progressRows, eventRows int64
	if err = queryer.QueryRowContext(ctx, `
		SELECT
			(SELECT COUNT(*) FROM default_owner_progress_backup WHERE migration_id=?),
			(SELECT COUNT(*) FROM default_owner_event_backup WHERE migration_id=?)
	`, options.MigrationID, options.MigrationID).Scan(&progressRows, &eventRows); err != nil {
		return defaultOwnerJournal{}, err
	}
	if progressRows != journal.ProgressRows || eventRows != journal.EventRows {
		return defaultOwnerJournal{}, errors.New("the specified default-owner backup row counts diverged from its checkpoint")
	}
	var storageProfileID string
	if err = queryer.QueryRowContext(ctx, `
		SELECT storage_profile_id FROM account_profiles
		WHERE subject_id=? AND profile_id=?
	`, options.OwnerSubject, defaultProfileID).Scan(&storageProfileID); err != nil {
		return defaultOwnerJournal{}, errors.New("the migrated owner profile mapping is missing")
	}
	if storageProfileID != defaultProfileID {
		return defaultOwnerJournal{}, errors.New("the migrated owner profile mapping has changed")
	}
	return journal, nil
}

func loadProgressTombstoneRecoveryCandidates(
	ctx context.Context,
	queryer migrationQueryer,
	journal defaultOwnerJournal,
) ([]progressTombstoneRecoveryCandidate, error) {
	rows, err := queryer.QueryContext(ctx, `
		SELECT
			backup.media_id, backup.media_type, backup.parent_series_id,
			backup.position_ms, backup.duration_ms, backup.completed,
			backup.played_at, backup.event_id, backup.updated_at, backup.revision,
			progress.event_id, progress.updated_at, progress.revision,
			remove_event.received_at
		FROM default_owner_progress_backup AS backup
		JOIN account_playback_progress AS progress
			ON progress.subject_id=?
			AND progress.profile_id=?
			AND progress.media_id=backup.media_id
		JOIN account_playback_events AS remove_event
			ON remove_event.subject_id=progress.subject_id
			AND remove_event.profile_id=progress.profile_id
			AND remove_event.event_id=progress.event_id
		JOIN default_owner_event_backup AS backup_event
			ON backup_event.migration_id=backup.migration_id
			AND backup_event.event_id=backup.event_id
		JOIN account_playback_events AS copied_event
			ON copied_event.subject_id=progress.subject_id
			AND copied_event.profile_id=progress.profile_id
			AND copied_event.event_id=backup_event.event_id
		WHERE backup.migration_id=?
			AND backup.removed=0
			AND backup.media_type IN ('MOVIE', 'EPISODE')
			AND progress.media_type=backup.media_type
			AND progress.parent_series_id=backup.parent_series_id
			AND progress.position_ms=backup.position_ms
			AND progress.duration_ms=backup.duration_ms
			AND progress.completed=backup.completed
			AND progress.removed=1
			AND progress.played_at=backup.played_at
			AND progress.event_id<>backup.event_id
			AND progress.event_id>backup.event_id
			AND progress.revision=backup.revision+1
			AND remove_event.media_id=backup.media_id
			AND remove_event.operation='REMOVE'
			AND remove_event.position_ms=0
			AND remove_event.duration_ms=0
			AND remove_event.completed=0
			AND remove_event.played_at=progress.played_at
			AND remove_event.client_played_at=backup.played_at
			AND remove_event.received_at=progress.updated_at
			AND backup_event.media_id=backup.media_id
			AND backup_event.operation='UPSERT'
			AND backup_event.position_ms=backup.position_ms
			AND backup_event.duration_ms=backup.duration_ms
			AND backup_event.completed=backup.completed
			AND backup_event.played_at=backup.played_at
			AND copied_event.media_id=backup_event.media_id
			AND copied_event.operation=backup_event.operation
			AND copied_event.position_ms=backup_event.position_ms
			AND copied_event.duration_ms=backup_event.duration_ms
			AND copied_event.completed=backup_event.completed
			AND copied_event.played_at=backup_event.played_at
			AND copied_event.client_played_at=backup_event.client_played_at
			AND copied_event.received_at=backup_event.received_at
			AND NOT EXISTS (
				SELECT 1 FROM default_owner_event_backup AS prior_event
				WHERE prior_event.migration_id=backup.migration_id
					AND prior_event.event_id=progress.event_id
			)
		ORDER BY backup.media_id
	`, journal.OwnerSubject, defaultProfileID, journal.MigrationID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var candidates []progressTombstoneRecoveryCandidate
	for rows.Next() {
		var candidate progressTombstoneRecoveryCandidate
		if err = rows.Scan(
			&candidate.MediaID, &candidate.MediaType, &candidate.ParentSeriesID,
			&candidate.PositionMS, &candidate.DurationMS, &candidate.Completed,
			&candidate.BackupPlayedAt, &candidate.BackupEventID,
			&candidate.BackupUpdatedAt, &candidate.BackupRevision,
			&candidate.TombstoneEventID, &candidate.TombstoneUpdatedAt,
			&candidate.TombstoneRevision, &candidate.TombstoneReceivedAt,
		); err != nil {
			return nil, err
		}
		candidates = append(candidates, candidate)
	}
	return candidates, rows.Err()
}

func digestProgressTombstoneRecoveryCandidates(
	options ProgressTombstoneRecoveryOptions,
	journal defaultOwnerJournal,
	candidates []progressTombstoneRecoveryCandidate,
) string {
	digest := sha256.New()
	_, _ = digest.Write([]byte(progressTombstoneRecoveryDigestPrefix + "\n"))
	encoder := json.NewEncoder(digest)
	_ = encoder.Encode(struct {
		MigrationID  string                               `json:"migration_id"`
		OwnerSubject string                               `json:"owner_subject"`
		SourceDigest string                               `json:"source_digest"`
		Candidates   []progressTombstoneRecoveryCandidate `json:"candidates"`
	}{
		MigrationID:  options.MigrationID,
		OwnerSubject: options.OwnerSubject,
		SourceDigest: journal.SourceDigest,
		Candidates:   candidates,
	})
	return hex.EncodeToString(digest.Sum(nil))
}

func progressTombstoneRecoveryTimestamp(
	candidates []progressTombstoneRecoveryCandidate,
	now time.Time,
) (int64, error) {
	recoveryAt := now.UTC().Truncate(time.Millisecond).UnixMilli()
	for _, candidate := range candidates {
		if candidate.BackupPlayedAt == math.MaxInt64 {
			return 0, errors.New("recovery refused: candidate timestamp cannot be advanced")
		}
		if candidate.BackupPlayedAt >= recoveryAt {
			recoveryAt = candidate.BackupPlayedAt + 1
		}
	}
	return recoveryAt, nil
}

func applyProgressTombstoneRecoveryCandidate(
	ctx context.Context,
	tx *sql.Tx,
	options ProgressTombstoneRecoveryOptions,
	candidate progressTombstoneRecoveryCandidate,
	recoveryAt int64,
) error {
	recoveryEventID := progressTombstoneRecoveryEventID(options, candidate)
	result, err := tx.ExecContext(ctx, `
		INSERT INTO account_playback_events(
			subject_id,profile_id,event_id,media_id,operation,position_ms,duration_ms,
			completed,played_at,client_played_at,received_at
		) VALUES(?,?,?,?,?,?,?,?,?,?,?)
	`, options.OwnerSubject, defaultProfileID, recoveryEventID, candidate.MediaID,
		progressOperationUpsert, candidate.PositionMS, candidate.DurationMS,
		candidate.Completed, recoveryAt, recoveryAt, recoveryAt)
	if err != nil {
		return fmt.Errorf("recovery event append failed: %w", err)
	}
	if rows, rowsErr := result.RowsAffected(); rowsErr != nil || rows != 1 {
		if rowsErr != nil {
			return rowsErr
		}
		return errors.New("recovery event append did not affect exactly one row")
	}

	result, err = tx.ExecContext(ctx, `
		UPDATE account_playback_progress
		SET media_type=?,parent_series_id=?,position_ms=?,duration_ms=?,completed=?,
			removed=0,played_at=?,event_id=?,updated_at=?,revision=revision+1
		WHERE subject_id=? AND profile_id=? AND media_id=?
			AND media_type=? AND parent_series_id=?
			AND position_ms=? AND duration_ms=? AND completed=? AND removed=1
			AND played_at=? AND event_id=? AND updated_at=? AND revision=?
	`, candidate.MediaType, candidate.ParentSeriesID, candidate.PositionMS,
		candidate.DurationMS, candidate.Completed, recoveryAt, recoveryEventID, recoveryAt,
		options.OwnerSubject, defaultProfileID, candidate.MediaID,
		candidate.MediaType, candidate.ParentSeriesID, candidate.PositionMS,
		candidate.DurationMS, candidate.Completed, candidate.BackupPlayedAt,
		candidate.TombstoneEventID, candidate.TombstoneUpdatedAt, candidate.TombstoneRevision)
	if err != nil {
		return fmt.Errorf("recovery compare-and-swap failed: %w", err)
	}
	if rows, rowsErr := result.RowsAffected(); rowsErr != nil || rows != 1 {
		if rowsErr != nil {
			return rowsErr
		}
		return errors.New("recovery refused because a candidate changed after review")
	}

	var mediaType, parentSeriesID, eventID string
	var positionMS, durationMS, completed, removed, playedAt, revision int64
	err = tx.QueryRowContext(ctx, `
		SELECT media_type,parent_series_id,position_ms,duration_ms,completed,removed,
			played_at,event_id,revision
		FROM account_playback_progress
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, options.OwnerSubject, defaultProfileID, candidate.MediaID).Scan(
		&mediaType, &parentSeriesID, &positionMS, &durationMS, &completed, &removed,
		&playedAt, &eventID, &revision,
	)
	if err != nil {
		return err
	}
	if mediaType != candidate.MediaType || parentSeriesID != candidate.ParentSeriesID ||
		positionMS != candidate.PositionMS || durationMS != candidate.DurationMS ||
		completed != candidate.Completed || removed != 0 || playedAt != recoveryAt ||
		eventID != recoveryEventID || revision != candidate.TombstoneRevision+1 {
		return errors.New("recovery postcondition failed for a repaired row")
	}
	return nil
}

func progressTombstoneRecoveryEventID(
	options ProgressTombstoneRecoveryOptions,
	candidate progressTombstoneRecoveryCandidate,
) string {
	digest := sha256.Sum256([]byte(
		progressTombstoneRecoveryDigestPrefix + "\x00" + options.OwnerSubject + "\x00" +
			options.MigrationID + "\x00" + candidate.MediaID + "\x00" + candidate.TombstoneEventID,
	))
	return progressTombstoneRecoveryEventPrefix + hex.EncodeToString(digest[:])
}
