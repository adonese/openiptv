package main

import (
	"context"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestDefaultOwnerMigrationDryRunCheckpointResumeAndRollback(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	ctx := context.Background()
	insertLegacyPlaybackForMigration(t, store, "movie-one", "event-one", 1000)

	dryRun, err := store.RunDefaultOwnerMigration(ctx, DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionDryRun, OwnerSubject: "account-owner", ServiceStoppedConfirmed: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if !dryRun.DryRun || dryRun.Phase != "DRY_RUN" || dryRun.ProgressRows != 1 || dryRun.EventRows != 1 || len(dryRun.SourceDigest) != 64 || dryRun.ClaimStatus != "available" {
		t.Fatalf("unexpected dry-run result: %+v", dryRun)
	}
	var journalRows int
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM default_owner_migrations`).Scan(&journalRows); err != nil || journalRows != 0 {
		t.Fatalf("dry-run journal rows=%d err=%v", journalRows, err)
	}

	options := DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: "migration-test-1", OwnerSubject: "account-owner", ServiceStoppedConfirmed: true,
	}
	if err = store.backupDefaultOwner(ctx, options); err != nil {
		t.Fatal(err)
	}
	journal, err := loadDefaultOwnerJournal(ctx, store.db, options.MigrationID)
	if err != nil || journal.Phase != defaultOwnerPhaseBackedUp {
		t.Fatalf("backup checkpoint=%+v err=%v", journal, err)
	}
	if _, err = store.EnsureAccountScope(ctx, options.OwnerSubject); err == nil || !strings.Contains(err.Error(), "migration is in progress") {
		t.Fatalf("bearer scope was created during backup checkpoint: %v", err)
	}
	// A write after the checkpoint must not silently enter the migration.
	insertLegacyPlaybackForMigration(t, store, "movie-later", "event-later", 2000)

	options.Action = defaultOwnerActionResume
	result, err := store.RunDefaultOwnerMigration(ctx, options)
	if err != nil {
		t.Fatal(err)
	}
	if result.Phase != defaultOwnerPhaseComplete || result.ProgressRows != 1 || result.EventRows != 1 || result.SourceDigest != dryRun.SourceDigest {
		t.Fatalf("unexpected resume result: %+v", result)
	}
	var mapping string
	if err = store.db.QueryRow(`SELECT storage_profile_id FROM account_profiles WHERE subject_id=? AND profile_id=?`, "account-owner", defaultProfileID).Scan(&mapping); err != nil || mapping != defaultProfileID {
		t.Fatalf("mapping=%q err=%v", mapping, err)
	}
	var accountRows, legacyRows int
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_progress WHERE subject_id=?`, "account-owner").Scan(&accountRows); err != nil || accountRows != 1 {
		t.Fatalf("account rows=%d err=%v", accountRows, err)
	}
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM playback_progress`).Scan(&legacyRows); err != nil || legacyRows != 2 {
		t.Fatalf("legacy rows=%d err=%v", legacyRows, err)
	}

	options.Action = defaultOwnerActionRollback
	rolledBack, err := store.RunDefaultOwnerMigration(ctx, options)
	if err != nil {
		t.Fatal(err)
	}
	if rolledBack.Phase != defaultOwnerPhaseRolledBack || rolledBack.ClaimStatus != "released" {
		t.Fatalf("unexpected rollback result: %+v", rolledBack)
	}
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM account_profiles WHERE subject_id=?`, "account-owner").Scan(&accountRows); err != nil || accountRows != 0 {
		t.Fatalf("rollback mappings=%d err=%v", accountRows, err)
	}
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM playback_progress`).Scan(&legacyRows); err != nil || legacyRows != 2 {
		t.Fatalf("rollback changed legacy rows=%d err=%v", legacyRows, err)
	}
	var backups int
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM default_owner_progress_backup WHERE migration_id=?`, options.MigrationID).Scan(&backups); err != nil || backups != 1 {
		t.Fatalf("rollback did not retain backup rows=%d err=%v", backups, err)
	}
}

func TestDefaultOwnerRollbackRefusesDivergedAccountData(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	ctx := context.Background()
	insertLegacyPlaybackForMigration(t, store, "movie-one", "event-one", 1000)
	options := DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: "migration-divergence", OwnerSubject: "account-owner", ServiceStoppedConfirmed: true,
	}
	if _, err = store.RunDefaultOwnerMigration(ctx, options); err != nil {
		t.Fatal(err)
	}
	if _, err = store.db.Exec(`
		UPDATE account_playback_progress SET position_ms=position_ms+1
		WHERE subject_id=? AND profile_id=? AND media_id='movie-one'
	`, options.OwnerSubject, defaultProfileID); err != nil {
		t.Fatal(err)
	}
	options.Action = defaultOwnerActionRollback
	if _, err = store.RunDefaultOwnerMigration(ctx, options); err == nil || !strings.Contains(err.Error(), "diverged") {
		t.Fatalf("rollback error=%v", err)
	}
	journal, err := loadDefaultOwnerJournal(ctx, store.db, options.MigrationID)
	if err != nil || journal.Phase != defaultOwnerPhaseComplete {
		t.Fatalf("failed rollback checkpoint=%+v err=%v", journal, err)
	}
	var mappings int
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM account_profiles WHERE subject_id=?`, options.OwnerSubject).Scan(&mappings); err != nil || mappings != 1 {
		t.Fatalf("failed rollback changed mapping count=%d err=%v", mappings, err)
	}
}

func TestDefaultOwnerMigrationRejectsWrongOwnerAndDuplicateActiveMigration(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	ctx := context.Background()
	options := DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: "migration-active", OwnerSubject: "account-owner",
	}
	if err = store.backupDefaultOwner(ctx, options); err != nil {
		t.Fatal(err)
	}
	if _, err = store.RunDefaultOwnerMigration(ctx, DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionResume, MigrationID: options.MigrationID, OwnerSubject: "different-owner", ServiceStoppedConfirmed: true,
	}); err == nil || !strings.Contains(err.Error(), "different owner") {
		t.Fatalf("wrong-owner resume error=%v", err)
	}
	if err = store.backupDefaultOwner(ctx, DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: "migration-second", OwnerSubject: "account-owner",
	}); err == nil || !strings.Contains(err.Error(), "another default-owner migration") {
		t.Fatalf("second active migration error=%v", err)
	}
}

func TestDefaultOwnerRollbackRefusesTransferredProfileStateChange(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	ctx := context.Background()
	options := DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: "migration-profile-change", OwnerSubject: "account-owner", ServiceStoppedConfirmed: true,
	}
	result, err := store.RunDefaultOwnerMigration(ctx, options)
	if err != nil {
		t.Fatal(err)
	}
	if result.ProfileStateRows["profiles"] != 1 || result.ProfileStateRows["recommendation_profile_pipeline_state"] != 1 {
		t.Fatalf("profile state inventory=%v", result.ProfileStateRows)
	}
	scope, err := store.EnsureAccountScope(ctx, options.OwnerSubject)
	if err != nil || scope.StorageProfileID != defaultProfileID {
		t.Fatalf("claimed scope=%+v err=%v", scope, err)
	}
	if _, err = store.AccountRecordInteractionBatch(ctx, scope, InteractionBatchRequest{Events: []InteractionEvent{{
		EventID: "post-claim-interaction", InstallationID: "install", SessionID: "session",
		MediaID: "media-after-claim", EventType: InteractionDetailsOpen,
		EventAt: time.Now().UTC().Truncate(time.Millisecond),
	}}}); err != nil {
		t.Fatal(err)
	}
	options.Action = defaultOwnerActionRollback
	if _, err = store.RunDefaultOwnerMigration(ctx, options); err == nil || !strings.Contains(err.Error(), "transferred profile state diverged") {
		t.Fatalf("rollback profile divergence error=%v", err)
	}
}

func TestDefaultOwnerRollbackRefusesAccountSubtitlePreferences(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	options := DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: "migration-subtitle-change",
		OwnerSubject: "account-owner", ServiceStoppedConfirmed: true,
	}
	if _, err := store.RunDefaultOwnerMigration(t.Context(), options); err != nil {
		t.Fatal(err)
	}
	scope, err := store.EnsureAccountScope(t.Context(), options.OwnerSubject)
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.PutAccountSubtitlePreference(t.Context(), scope, movie.ID, SubtitlePreferencePutRequest{
		Selection: SubtitleSelection{Kind: subtitleSelectionOff},
		ChangedAt: time.Now().UTC().Truncate(time.Millisecond), EventID: "subtitle-after-claim",
	}); err != nil {
		t.Fatal(err)
	}
	options.Action = defaultOwnerActionRollback
	if _, err := store.RunDefaultOwnerMigration(t.Context(), options); err == nil ||
		!strings.Contains(err.Error(), "subtitle preferences diverged") {
		t.Fatalf("rollback subtitle preference guard error=%v", err)
	}
	var rows int
	if err := store.db.QueryRow(`
		SELECT COUNT(*) FROM account_subtitle_preferences WHERE subject_id=?
	`, options.OwnerSubject).Scan(&rows); err != nil || rows != 1 {
		t.Fatalf("guarded subtitle rows=%d err=%v", rows, err)
	}
}

func TestDefaultOwnerMutationRequiresDisabledLegacyAndStoppedWriters(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	base := DefaultOwnerMigrationOptions{
		Action:       defaultOwnerActionApply,
		MigrationID:  "migration-guardrails",
		OwnerSubject: "account-owner",
	}
	legacyEnabled := base
	legacyEnabled.LegacyCompatibilityEnabled = true
	if _, err = store.RunDefaultOwnerMigration(t.Context(), legacyEnabled); err == nil || !strings.Contains(err.Error(), "disable legacy_personalization") {
		t.Fatalf("legacy compatibility guard error=%v", err)
	}
	if _, err = store.RunDefaultOwnerMigration(t.Context(), base); err == nil || !strings.Contains(err.Error(), "writers are stopped") {
		t.Fatalf("stopped-writer acknowledgment guard error=%v", err)
	}
}

func TestValidateDefaultOwnerMigrationOptionsBeforeStoreOpen(t *testing.T) {
	tests := []struct {
		name       string
		options    DefaultOwnerMigrationOptions
		wantAction string
		wantError  string
	}{
		{
			name: "normalizes dry run",
			options: DefaultOwnerMigrationOptions{
				Action: "  DRY-RUN ", OwnerSubject: "account-owner", ServiceStoppedConfirmed: true,
			},
			wantAction: defaultOwnerActionDryRun,
		},
		{
			name: "rejects unsupported action",
			options: DefaultOwnerMigrationOptions{
				Action: "delete", OwnerSubject: "account-owner", ServiceStoppedConfirmed: true,
			},
			wantError: "unsupported default-owner migration action",
		},
		{
			name: "requires owner subject",
			options: DefaultOwnerMigrationOptions{
				Action: defaultOwnerActionDryRun, ServiceStoppedConfirmed: true,
			},
			wantError: "explicit valid default-owner subject",
		},
		{
			name: "requires migration id for apply",
			options: DefaultOwnerMigrationOptions{
				Action: defaultOwnerActionApply, OwnerSubject: "account-owner", ServiceStoppedConfirmed: true,
			},
			wantError: "safe explicit migration ID",
		},
		{
			name: "requires legacy disabled for apply",
			options: DefaultOwnerMigrationOptions{
				Action: defaultOwnerActionApply, MigrationID: "migration-one", OwnerSubject: "account-owner",
				LegacyCompatibilityEnabled: true, ServiceStoppedConfirmed: true,
			},
			wantError: "disable legacy_personalization",
		},
		{
			name: "requires stopped writers for dry run",
			options: DefaultOwnerMigrationOptions{
				Action: defaultOwnerActionDryRun, OwnerSubject: "account-owner",
			},
			wantError: "including dry-run",
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			validated, err := validateDefaultOwnerMigrationOptions(test.options)
			if test.wantError != "" {
				if err == nil || !strings.Contains(err.Error(), test.wantError) {
					t.Fatalf("validation error=%v, want substring %q", err, test.wantError)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			if validated.Action != test.wantAction {
				t.Fatalf("action=%q, want %q", validated.Action, test.wantAction)
			}
		})
	}
}

func TestEnsureAccountScopeRejectsUnjournaledDefaultClaim(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	if _, err = store.db.Exec(`
		INSERT INTO account_profiles(subject_id,profile_id,storage_profile_id,created_at,updated_at)
		VALUES('unverified-owner','default','default',1,1)
	`); err != nil {
		t.Fatal(err)
	}
	if _, err = store.EnsureAccountScope(t.Context(), "unverified-owner"); err == nil || !strings.Contains(err.Error(), "ownership checkpoint") {
		t.Fatalf("unjournaled claim error=%v", err)
	}
}

func insertLegacyPlaybackForMigration(t *testing.T, store *Store, mediaID, eventID string, playedAt int64) {
	t.Helper()
	if _, err := store.db.Exec(`
		INSERT INTO playback_progress(
			media_id,media_type,parent_series_id,position_ms,duration_ms,completed,
			removed,played_at,event_id,updated_at,revision
		) VALUES(?, 'MOVIE', '', 100, 1000, 0, 0, ?, ?, ?, 1)
	`, mediaID, playedAt, eventID, playedAt); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`
		INSERT INTO playback_events(
			event_id,media_id,operation,position_ms,duration_ms,completed,played_at,
			client_played_at,received_at
		) VALUES(?, ?, 'UPSERT', 100, 1000, 0, ?, ?, ?)
	`, eventID, mediaID, playedAt, playedAt, playedAt); err != nil {
		t.Fatal(err)
	}
}

// The owner migration never copies interaction_events: the claim maps the owner to the
// default profile in place, and those rows only enter its tamper digest. A rating's surface
// arrives on a new, immutable row (a changed surface on a retry is a conflict), so the digest
// already covers it; adding the column to that query would change the digest of every
// checkpoint recorded before it and fail their verification.
func TestDefaultOwnerMigrationKeepsRatingSurfacesInPlaceAndDetectsNewOnes(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	ctx := context.Background()
	rating := func(id, surface string) InteractionEvent {
		return InteractionEvent{EventID: id, InstallationID: "install", SessionID: "session", MediaID: "media-rated",
			EventType: InteractionLovedIt, Surface: surface, EventAt: time.Now().UTC().Truncate(time.Millisecond)}
	}
	if _, err = store.RecordInteractionBatch(ctx, InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: []InteractionEvent{rating("before-claim", "player_pause")},
	}); err != nil {
		t.Fatal(err)
	}
	options := DefaultOwnerMigrationOptions{
		Action: defaultOwnerActionApply, MigrationID: "migration-surfaces", OwnerSubject: "account-owner", ServiceStoppedConfirmed: true,
	}
	if _, err = store.RunDefaultOwnerMigration(ctx, options); err != nil {
		t.Fatal(err)
	}
	scope, err := store.EnsureAccountScope(ctx, options.OwnerSubject)
	if err != nil || scope.StorageProfileID != defaultProfileID {
		t.Fatalf("claimed scope=%+v err=%v", scope, err)
	}
	var surface string
	if err = store.db.QueryRow(`SELECT surface FROM interaction_events WHERE profile_id=? AND event_id='before-claim'`,
		scope.StorageProfileID).Scan(&surface); err != nil || surface != "player_pause" {
		t.Fatalf("the claimed profile's rating surface = %q, %v", surface, err)
	}
	options.Action = defaultOwnerActionResume
	if _, err = store.RunDefaultOwnerMigration(ctx, options); err != nil {
		t.Fatalf("verifying the completed checkpoint: %v", err)
	}
	if _, err = store.AccountRecordInteractionBatch(ctx, scope, InteractionBatchRequest{
		Events: []InteractionEvent{rating("after-claim", "player_end")},
	}); err != nil {
		t.Fatal(err)
	}
	options.Action = defaultOwnerActionRollback
	if _, err = store.RunDefaultOwnerMigration(ctx, options); err == nil || !strings.Contains(err.Error(), "transferred profile state diverged") {
		t.Fatalf("rollback after a new rating error=%v", err)
	}
}
